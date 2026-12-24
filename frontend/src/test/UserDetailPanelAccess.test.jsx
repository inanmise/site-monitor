import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, act } from './test-utils.jsx'
import UserDetailPanel from '../components/admin/UserDetailPanel.jsx'
import { canSeeEffectiveAccess } from '../components/admin/userdetail/userDetailModel.js'

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))

const perms = vi.hoisted(() => ({ scope: null }))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({ scope: perms.scope, canView: () => true, canEdit: () => true, canExecute: () => true, loaded: true, failed: false }),
}))

vi.mock('../api/client', () => ({
  formatDateSec: (s) => s ?? '',
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    admin: {
      getContacts: vi.fn(), getPermissionMatrix: vi.fn(), history: vi.fn(), userPush: { explain: vi.fn() },
      userTeamMembership: vi.fn(), userEffectiveAccess: vi.fn(),
    },
  }),
}))
import { api } from '../api/client'

/**
 * 2026-12-24 güvenlik: "Etkin erişim" sekmesi sunucu kapısının aynası — global yönetici ya da hedefin birincil
 * takımını YÖNETEN müdür (USER / TEAM_ADMIN hedefi). Geçemeyen için sekme yok, istek yok, hata bandı yok.
 */
const TEAMS = [{ id: 1, name: 'Takım A' }, { id: 2, name: 'Takım B' }]
const USER = {
  id: 7, username: 'KULLANICI_A', display_name: 'Kullanıcı A', system_role: 'USER', team_id: 1, team_ids: [1],
  active: true, auth_source: 'LOCAL',
}

async function renderPanel(props = {}) {
  let out
  await act(async () => { out = render(<UserDetailPanel user={USER} teams={TEAMS} isAdmin onClose={() => {}} {...props} />) })
  return out
}
const accessTab = () => screen.queryByRole('tab', { name: /^Effective access/ })

describe('canSeeEffectiveAccess — sunucu kapısının aynası', () => {
  it.each([
    [{ isAdmin: false, globalAdmin: true, scope: null, user: USER }, false],
    [{ isAdmin: true, globalAdmin: true, scope: null, user: { ...USER, system_role: 'ADMIN' } }, true],
    [{ isAdmin: true, globalAdmin: false, scope: { manage_team_ids: [1] }, user: USER }, true],
    [{ isAdmin: true, globalAdmin: false, scope: { manage_team_ids: ['1'] }, user: { ...USER, system_role: 'TEAM_ADMIN' } }, true],
    [{ isAdmin: true, globalAdmin: false, scope: { manage_team_ids: [2] }, user: USER }, false],
    [{ isAdmin: true, globalAdmin: false, scope: { manage_team_ids: [1] }, user: { ...USER, system_role: 'AUDIT' } }, false],
    [{ isAdmin: true, globalAdmin: false, scope: { manage_team_ids: [1] }, user: { ...USER, system_role: 'ADMIN' } }, false],
    [{ isAdmin: true, globalAdmin: false, scope: { manage_team_ids: [1] }, user: { ...USER, team_id: null } }, false],
    [{ isAdmin: true, globalAdmin: false, scope: null, user: USER }, false],
    [{ isAdmin: true, globalAdmin: false, scope: {}, user: USER }, false],
    // Global görüntüleyici (AUDIT, 2026-12-24): yönetici değil ama users.list görüntüleme izniyle sunucu açar
    [{ isAdmin: false, globalAdmin: false, scope: { global_viewer: true }, user: USER, canListUsers: true }, true],
    [{ isAdmin: false, globalAdmin: false, scope: { global_viewer: true }, user: { ...USER, system_role: 'ADMIN', team_id: 2 }, canListUsers: true }, true],
    [{ isAdmin: false, globalAdmin: false, scope: { global_viewer: true }, user: USER, canListUsers: false }, false],
    [{ isAdmin: false, globalAdmin: false, scope: { global_viewer: true }, user: USER }, false],
    [{ isAdmin: false, globalAdmin: false, scope: { global_viewer: 'true' }, user: USER, canListUsers: true }, false],
    [{ isAdmin: false, globalAdmin: false, scope: {}, user: USER, canListUsers: true }, false],
  ])('%j → %s', (input, expected) => {
    expect(canSeeEffectiveAccess(input)).toBe(expected)
  })
})

describe('UserDetailPanel — Etkin erişim sekmesi kapısı', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    perms.scope = null
    api.admin.userTeamMembership.mockResolvedValue({ success: true, data: { user_id: 7, memberships: [] } })
    api.admin.getContacts.mockResolvedValue({ success: true, data: [] })
    api.admin.getPermissionMatrix.mockResolvedValue({ success: true, catalog: [], grants: [] })
    api.admin.history.mockResolvedValue({ success: true, items: [], total: 0, page: 0, size: 10, total_pages: 0 })
    api.admin.userPush.explain.mockResolvedValue({ success: true, members: [] })
    api.admin.userEffectiveAccess.mockResolvedValue({ success: true, data: { permissions: { role: 'USER', allowed_actions: 3 } } })
  })

  it('takımı yöneten kapsamlı müdür: sekme görünür, açılınca okunur', async () => {
    perms.scope = { global_admin: false, manage_team_ids: [1] }
    await renderPanel({ globalAdmin: false })
    expect(accessTab()).toBeInTheDocument()
    expect(api.admin.userEffectiveAccess).not.toHaveBeenCalled()
    fireEvent.mouseDown(accessTab(), { button: 0 })
    await waitFor(() => expect(api.admin.userEffectiveAccess).toHaveBeenCalledWith(7))
  })

  it('global yönetici: kapsam okunmasa da sekme görünür', async () => {
    await renderPanel({ globalAdmin: true, user: { ...USER, system_role: 'ADMIN', team_id: 2 } })
    expect(accessTab()).toBeInTheDocument()
  })

  it('takımı GÖREN ama yönetmeyen müdür: sekme yok, istek yok, hata yok', async () => {
    perms.scope = { global_admin: false, manage_team_ids: [2] }
    await renderPanel({ globalAdmin: false })
    await waitFor(() => expect(screen.getByRole('tab', { name: /^Teams/ })).toBeInTheDocument())
    expect(accessTab()).toBeNull()
    expect(api.admin.userEffectiveAccess).not.toHaveBeenCalled()
    expect(screen.queryByText(/effective access could not/i)).toBeNull()
  })

  it('ADMIN / AUDIT hedefi kapsamlı müdüre kapalı; kapsam bilinmiyorsa da kapalı', async () => {
    perms.scope = { global_admin: false, manage_team_ids: [1] }
    const { unmount } = await renderPanel({ globalAdmin: false, user: { ...USER, system_role: 'AUDIT' } })
    expect(accessTab()).toBeNull()
    unmount()
    perms.scope = null
    await renderPanel({ globalAdmin: false })
    expect(accessTab()).toBeNull()
    expect(api.admin.userEffectiveAccess).not.toHaveBeenCalled()
  })

  it('AUDIT (global görüntüleyici): yönetici olmadan da sekme görünür ve okunur — sunucu kapısının aynası', async () => {
    perms.scope = { global_admin: false, global_viewer: true }
    await renderPanel({ isAdmin: false, globalAdmin: false, user: { ...USER, system_role: 'ADMIN', team_id: 2 } })
    expect(accessTab()).toBeInTheDocument()
    fireEvent.mouseDown(accessTab(), { button: 0 })
    await waitFor(() => expect(api.admin.userEffectiveAccess).toHaveBeenCalledWith(7))
  })

  it('yönetici değil (USER / TEAM_ADMIN oturumu): sekme yok', async () => {
    perms.scope = { global_admin: false, manage_team_ids: [1] }
    await renderPanel({ isAdmin: false })
    expect(accessTab()).toBeNull()
    expect(api.admin.userEffectiveAccess).not.toHaveBeenCalled()
  })

  it('initialTab="access" geçemeyen için Genel Bakış\'a düşer, istek atılmaz', async () => {
    perms.scope = { global_admin: false, manage_team_ids: [2] }
    await renderPanel({ globalAdmin: false, initialTab: 'access' })
    expect(screen.getByRole('tab', { name: /Overview/ })).toHaveAttribute('aria-selected', 'true')
    expect(api.admin.userEffectiveAccess).not.toHaveBeenCalled()
  })
})
