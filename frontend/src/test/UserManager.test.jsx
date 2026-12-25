import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from '@testing-library/react'
import { LangProvider } from '../i18n/index.jsx'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

/**
 * KULLANICI YÖNETİMİ — kimin hangi takımı gördüğünü belirleyen ekran; kendi testi yoktu
 * (AdminPanel.test.jsx bileşeni vi.mock'luyor → dolaylı kapsam sahte).
 *
 * En pahalı sessiz hata YETKİ GENİŞLEMESİ: kaydetme payload'ı takım yöneticisinin kendi takımını
 * DEĞİL formdaki takımı gönderirse, takım yöneticisi kendi kullanıcısını başka takıma ekleyip o
 * takımın tüm sertifika/alarm verisini okutabilir. Bu kural yalnız `save()` içindeki tek satırda
 * yaşıyor ve arayüzde hiçbir belirtisi yok — bu yüzden testle kilitleniyor.
 *
 * İkinci sınıf: "TEK ADMIN" ve "kendini silme" korumaları. Kaybolurlarsa sistem admin'siz kalır
 * (kimse yetki veremez) ve bu ancak bir sonraki yönetim işinde fark edilir.
 */
const confirmMock = vi.fn(() => Promise.resolve(true))
const toastMock = { success: vi.fn(), error: vi.fn(), info: vi.fn() }

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))

vi.mock('../api/client', () => ({
  formatDate: (s) => String(s ?? ''),
  api: withApiFallback({ admin: {
    searchUsers: vi.fn(),
    createUser: vi.fn(),
    updateUser: vi.fn(),
    deleteUser: vi.fn(),
    unlockUser: vi.fn(),
    unlockUserRole: vi.fn(),
    unlockUserOrgRole: vi.fn(),
    unlockUserTeams: vi.fn(),
    getUserAvatar: vi.fn(),
  } }),
}))
vi.mock('../components/ui/Dialog.jsx', () => ({
  useDialog: () => ({ showConfirm: confirmMock }),
  DialogProvider: ({ children }) => children,
}))
vi.mock('../components/ui/Toast.jsx', () => ({
  useToast: () => toastMock,
  ToastProvider: ({ children }) => children,
}))

import { api } from '../api/client'
import UserManager from '../components/admin/UserManager.jsx'

const TEAMS = [{ id: 5, name: 'SY-A' }, { id: 9, name: 'SY-B' }]

const USERS = [
  { id: 1, username: 'ali', display_name: 'Ali V', email: 'ali@example.com',
    system_role: 'USER', team_ids: [5], active: true },
  { id: 2, username: 'admin2', display_name: 'Admin İki', email: 'a2@example.com',
    system_role: 'ADMIN', team_ids: [5], active: true },
  { id: 3, username: 'kilitli', display_name: 'Kilitli K', email: 'k@example.com',
    system_role: 'USER', team_ids: [9], active: true, permanent_lock: true },
  // Takım kilidi (2026-09-18): admin üyeliği elle değiştirdi → LDAP girişi ezmez; rozet + "AD'ye geri ver"
  { id: 4, username: 'cokTakim', display_name: 'Çok Takım', email: 'ct@example.com',
    system_role: 'USER', team_ids: [5, 9], active: true, team_locked: true },
  // LDAP alan kilidi (2026-09-30): e-posta + ünvan elle düzenlendi → düzenleme formunda kilit ipucu
  { id: 5, username: 'adkisi', display_name: 'AD Kişi', email: 'ad@example.com', system_role: 'USER', team_ids: [5], active: true,
    auth_source: 'LDAP', title: 'Elle Ünvan', locked_field_keys: ['email', 'title'] },
]

// Varsayılan görüntüleyici GLOBAL yönetici (20.165.1: ADMIN / AUDIT satırları ve sonlandırma yalnız ona; kapsamlı müdür
// senaryoları `globalAdmin: false` ile dosyanın sonunda ayrıca sınanır)
const renderUm = (props = {}) => render(
  <LangProvider>
    <UserManager systemRole="ADMIN" globalAdmin currentUsername="admin1" teams={TEAMS} {...props} />
  </LangProvider>
)

/**
 * Paylaşılan düzenleyici (2026-10-02): düzenlemede değişiklik yokken Kaydet KAPALI. Kayıt yükünü sınayan testler önce
 * zararsız bir alanı (görünen ad) değiştirir; takım / rol / id iddiaları aynı kalır.
 */
function touchDisplayName(current) {
  fireEvent.change(screen.getByDisplayValue(current), { target: { value: `${current} (güncel)` } })
}

async function openRowMenu(username) {
  const row = (await screen.findByText(username)).closest('tr')
  pressMenuTrigger(within(row).getByRole('button', { name: /işlem|actions/i }))
}

describe('UserManager', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    confirmMock.mockResolvedValue(true)
    api.admin.searchUsers.mockResolvedValue({
      success: true, data: USERS, total: USERS.length, page: 0, active_admin_count: 2,
    })
    api.admin.updateUser.mockResolvedValue({ success: true })
    api.admin.createUser.mockResolvedValue({ success: true })
    api.admin.deleteUser.mockResolvedValue({ success: true })
    api.admin.unlockUser.mockResolvedValue({ success: true })
  })

  it('kullanıcıları ve takım adlarını basar', async () => {
    renderUm()
    expect(await screen.findByText('ali')).toBeInTheDocument()
    expect(screen.getAllByText('SY-A').length).toBeGreaterThan(0)
  })

  // ── Yetki genişlemesi ────────────────────────────────────────────────────────

  it('TEAM_ADMIN kaydında takım KENDİ takımına sabitlenir (formdaki değer dikkate alınmaz)', async () => {
    renderUm({ systemRole: 'TEAM_ADMIN', ownTeamId: 9 })
    await openRowMenu('ali')                       // team_ids: [5]
    fireEvent.click(await screen.findByText(/^Düzenle$|^Edit$/))
    fireEvent.click(await screen.findByRole('button', { name: /^Kaydet$|^Save$/ }))

    await waitFor(() => expect(api.admin.updateUser).toHaveBeenCalled())
    const [id, payload] = api.admin.updateUser.mock.calls[0]
    expect(id).toBe(1)
    expect(payload.team_ids).toEqual([9])               // kendi takımı — formdaki 5 DEĞİL
    expect(payload.team_id).toBe(9)
  })

  it('ADMIN kaydında kullanıcının takım seçimi KORUNUR', async () => {
    renderUm()
    await openRowMenu('ali')
    fireEvent.click(await screen.findByText(/^Düzenle$|^Edit$/))
    touchDisplayName('Ali V')                      // 2026-10-02: değişiklik yokken Kaydet kapalı
    fireEvent.click(await screen.findByRole('button', { name: /^Kaydet$|^Save$/ }))

    await waitFor(() => expect(api.admin.updateUser).toHaveBeenCalled())
    // Takım kümesi DEĞİŞMEDİ → anahtar gitmez, sunucu üyeliğe dokunmaz (20.165.1, UIA-1); TEAM_ADMIN sabitlemesi uygulanmaz
    expect(api.admin.updateUser.mock.calls[0][1]).not.toHaveProperty('team_ids')
  })

  it('düzenleme DOĞRU kullanıcıyı hedefler (satır→id eşlemesi kaymaz)', async () => {
    renderUm()
    await openRowMenu('kilitli')                        // üçüncü satır → id=3
    fireEvent.click(await screen.findByText(/^Düzenle$|^Edit$/))
    touchDisplayName('Kilitli K')
    fireEvent.click(await screen.findByRole('button', { name: /^Kaydet$|^Save$/ }))

    await waitFor(() => expect(api.admin.updateUser).toHaveBeenCalled())
    expect(api.admin.updateUser.mock.calls[0][0]).toBe(3)
    expect(api.admin.createUser).not.toHaveBeenCalled()   // düzenleme create'e düşmemeli
  })

  // ── Silme korumaları ────────────────────────────────────────────────────────

  it('SİLME onay ister; iptalde kullanıcı silinmez', async () => {
    confirmMock.mockResolvedValue(false)
    renderUm()
    await openRowMenu('ali')
    fireEvent.click(await screen.findByText(/^Sil$|^Delete$/))

    await waitFor(() => expect(confirmMock).toHaveBeenCalled())
    expect(api.admin.deleteUser).not.toHaveBeenCalled()
  })

  it('onaylanınca doğru id ile silinir ve liste yenilenir', async () => {
    renderUm()
    const before = api.admin.searchUsers.mock.calls.length
    await openRowMenu('ali')
    fireEvent.click(await screen.findByText(/^Sil$|^Delete$/))

    await waitFor(() => expect(api.admin.deleteUser).toHaveBeenCalledWith(1))
    await waitFor(() => expect(api.admin.searchUsers.mock.calls.length).toBeGreaterThan(before))
  })

  it('KENDİNİ silme seçeneği menüde YOK (kullanıcı kendi erişimini kesemez)', async () => {
    renderUm({ currentUsername: 'ali' })
    await openRowMenu('ali')

    expect(await screen.findByText(/^Düzenle$|^Edit$/)).toBeInTheDocument()   // menü açık
    expect(screen.queryByText(/^Sil$|^Delete$/)).toBeNull()
  })

  it('SON aktif admin silinemez — rozet gösterilir ve menüde silme yok', async () => {
    api.admin.searchUsers.mockResolvedValue({
      success: true, data: USERS, total: 3, page: 0, active_admin_count: 1,
    })
    renderUm()
    await openRowMenu('admin2')

    expect(screen.queryByText(/^Sil$|^Delete$/)).toBeNull()
    expect(screen.getByText(/TEK ADMIN|LAST ADMIN/)).toBeInTheDocument()
  })

  it('silme sunucuda reddedilirse hata bildirilir, başarı denmez', async () => {
    api.admin.deleteUser.mockResolvedValue({ success: false, error: 'son admin' })
    renderUm()
    await openRowMenu('ali')
    fireEvent.click(await screen.findByText(/^Sil$|^Delete$/))

    await waitFor(() => expect(toastMock.error).toHaveBeenCalled())
    expect(toastMock.success).not.toHaveBeenCalled()
  })

  // ── Doğrulama / kilit açma ──────────────────────────────────────────────────

  it('geçersiz e-posta kaydetmeyi ENGELLER (istek hiç gitmez)', async () => {
    renderUm()
    await openRowMenu('ali')
    fireEvent.click(await screen.findByText(/^Düzenle$|^Edit$/))

    const emailInput = document.querySelector('input[value="ali@example.com"]')
    fireEvent.change(emailInput, { target: { value: 'bozuk-adres' } })
    fireEvent.click(screen.getByRole('button', { name: /^Kaydet$|^Save$/ }))

    await waitFor(() => expect(screen.getByText(/Geçerli bir e-posta|valid email/i)).toBeInTheDocument())
    expect(api.admin.updateUser).not.toHaveBeenCalled()
  })

  it('kilit açma yalnız KİLİTLİ kullanıcıda görünür ve doğru id ile çağrılır', async () => {
    renderUm()
    await openRowMenu('ali')                       // permanent_lock yok
    expect(screen.queryByText(/Kilidi Aç|Unlock/i)).toBeNull()
    fireEvent.keyDown(document, { key: 'Escape' })

    await openRowMenu('kilitli')
    fireEvent.click(await screen.findByText(/Kilidi Aç|Unlock/i))

    await waitFor(() => expect(api.admin.unlockUser).toHaveBeenCalledWith(3))
  })

  // Kullanıcı değişiklik geçmişi sunucuda yalnız GLOBAL yönetici (requireNotScopedAdmin → kapsamlı müdüre 403):
  // kapsamlı müdür (ADMIN, globalAdmin=false) satır menüsünde "Değişiklik Geçmişi"ni ve alttaki geçmiş bölümünü görmez.
  it('kullanıcı geçmişi: kapsamlı müdürde menü öğesi ve geçmiş bölümü YOK; global yöneticide var', async () => {
    const HIST_RE = /^(Değişiklik Geçmişi|Change History)$/
    const first = renderUm({ globalAdmin: false })
    await openRowMenu('ali')
    expect(await screen.findByRole('menuitem', { name: /^(Düzenle|Edit)$/ })).toBeInTheDocument()
    expect(screen.queryByRole('menuitem', { name: HIST_RE })).toBeNull()
    expect(screen.queryByText(HIST_RE)).toBeNull()
    fireEvent.keyDown(document, { key: 'Escape' })
    first.unmount()

    renderUm({ globalAdmin: true })
    await openRowMenu('ali')
    expect(await screen.findByRole('menuitem', { name: HIST_RE })).toBeInTheDocument()
  })

  it('takım kilidi: rozet yalnız team_locked kullanıcıda; menüden "AD-ye geri ver" doğru id ile çağrılır', async () => {
    api.admin.unlockUserTeams.mockResolvedValue({ success: true })
    renderUm()
    const lockedRow = (await screen.findByText('cokTakim')).closest('tr')
    // kilit artık emoji değil: lucide Lock rozeti (role=img, adı ipucu metni)
    expect(within(lockedRow).getByRole('img', { name: /Takımlar kilitli|Teams locked/i })).toHaveAttribute('data-lock', 'team')
    const plainRow = screen.getByText('ali').closest('tr')
    expect(within(plainRow).queryByRole('img', { name: /Takımlar kilitli|Teams locked/i })).toBeNull()

    await openRowMenu('ali')
    expect(screen.queryByText(/Takımları AD'ye geri ver|Return teams to AD/i)).toBeNull()
    fireEvent.keyDown(document, { key: 'Escape' })

    await openRowMenu('cokTakim')
    fireEvent.click(await screen.findByText(/Takımları AD'ye geri ver|Return teams to AD/i))
    await waitFor(() => expect(api.admin.unlockUserTeams).toHaveBeenCalledWith(4))
  })

  it('LDAP kullanıcısının düzenleme formunda AD alanlarının altında kilit / "AD\'den gelir" ipucu; yerel kullanıcıda ipucu yok', async () => {
    renderUm()
    await openRowMenu('adkisi')
    fireEvent.click(await screen.findByText(/^Düzenle$|^Edit$/))
    let dlg = await screen.findByRole('dialog')
    // Kilitli alan rozeti (data-lock="field" + data-field), form sırasıyla: e-posta önce, ünvan sonra
    expect([...dlg.querySelectorAll('[data-lock="field"]')].map((e) => e.getAttribute('data-field'))).toEqual(['email', 'title'])
    expect(within(dlg).getAllByText(/Kilitli: elle düzenlendi|Locked: edited by hand/)).toHaveLength(2)
    // Kilitsiz AD alanları (11 − 2): görünen ad, sicil, ad, soyad, telefon, departman, seviye, müdürlük, müdür
    expect(within(dlg).getAllByText(/AD'den gelir — düzenlersen kilitlenir|Comes from AD — editing it locks the field/)).toHaveLength(9)
    // İpucu alana aria-describedby ile bağlı (ekran okuyucu okur)
    const emailInput = dlg.querySelector('input[value="ad@example.com"]')
    expect(emailInput).toHaveAttribute('aria-describedby')
    expect(document.getElementById(emailInput.getAttribute('aria-describedby').split(' ')[0])).toHaveTextContent(/Kilitli|Locked/)
    fireEvent.click(within(dlg).getByRole('button', { name: /^İptal$|^Cancel$/ }))
    await waitFor(() => expect(screen.queryByRole('dialog')).toBeNull())

    await openRowMenu('ali')                       // yerel hesap
    fireEvent.click(await screen.findByText(/^Düzenle$|^Edit$/))
    dlg = await screen.findByRole('dialog')
    expect(dlg.querySelector('[data-lock="field"]')).toBeNull()
    expect(within(dlg).queryByText(/AD'den gelir|Comes from AD/)).toBeNull()
    expect(within(dlg).queryByText(/Kilitli: elle düzenlendi|Locked: edited by hand/)).toBeNull()
  })

  it('kaydetme reddedilirse modal AÇIK kalır ve hata gösterilir', async () => {
    api.admin.updateUser.mockResolvedValue({ success: false, error: 'çakışma' })
    renderUm()
    await openRowMenu('ali')
    fireEvent.click(await screen.findByText(/^Düzenle$|^Edit$/))
    touchDisplayName('Ali V')
    fireEvent.click(await screen.findByRole('button', { name: /^Kaydet$|^Save$/ }))

    await waitFor(() => expect(screen.getByText('çakışma')).toBeInTheDocument())
    expect(screen.getByRole('button', { name: /^Kaydet$|^Save$/ })).toBeInTheDocument()
    expect(toastMock.success).not.toHaveBeenCalled()
  })
})

// ── 20.165.1 bugfix (PKG-8a): kapsamlı müdür (ADMIN, global değil) ─────────────────────────────────────────────────────
describe('UserManager — kapsamlı müdür (UIA-13 / A7 / A8)', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    api.admin.searchUsers.mockResolvedValue({ success: true, data: USERS, total: USERS.length, page: 0, active_admin_count: 2 })
    api.admin.updateUser.mockResolvedValue({ success: true })
  })
  const menuLabels = async (username) => {
    await openRowMenu(username)
    return (await screen.findAllByRole('menuitem')).map((m) => m.textContent)
  }

  it('ADMIN satırında Düzenle / Geçici şifre / Sil YOK (sunucu requireCanAdministerTarget 403); USER satırında Düzenle VAR', async () => {
    renderUm({ globalAdmin: false })
    const adminRow = (await screen.findByText('admin2')).closest('tr')
    expect(within(adminRow).queryByRole('button', { name: /işlem|actions/i })).toBeNull()   // gösterilecek eylem kalmadı
    const labels = await menuLabels('ali')
    expect(labels.join('|')).toMatch(/Düzenle|Edit/)
  })

  it('ADMIN satırının rol / org rol / takım kilidi kapsamlı müdüre SUNULMAZ (sunucu 403, 2026-12-25); global yönetici kaldırır', async () => {
    const lockedAdmin = { ...USERS[1], role_locked: true, org_role_locked: true, team_locked: true }
    api.admin.searchUsers.mockResolvedValue({ success: true, data: [USERS[0], lockedAdmin], total: 2, page: 0, active_admin_count: 2 })
    api.admin.unlockUserRole.mockResolvedValue({ success: true })
    const { unmount } = renderUm({ globalAdmin: false })
    const adminRow = (await screen.findByText('admin2')).closest('tr')
    // menüde kalan tek öğe kilit kaldırma olurdu — hiçbiri sunulmaz, eylem düğmesi de çizilmez
    expect(within(adminRow).queryByRole('button', { name: /işlem|actions/i })).toBeNull()
    unmount()

    renderUm()
    const labels = await menuLabels('admin2')
    expect(labels.join('|')).toMatch(/Rolü AD'ye geri ver|Return role to AD/)
    expect(labels.join('|')).toMatch(/Takımları AD'ye geri ver|Return teams to AD/)
    fireEvent.click(await screen.findByRole('menuitem', { name: /Rolü AD'ye geri ver|Return role to AD/ }))
    await waitFor(() => expect(api.admin.unlockUserRole).toHaveBeenCalledWith(2))
  })

  it('LDAP hesapta "Geçici şifre gönder" YOK (parolayı AD yönetir, sunucu reddeder); yerel hesapta VAR', async () => {
    renderUm()
    const ldap = await menuLabels('adkisi')
    expect(ldap.join('|')).not.toMatch(/Reset Password|Şifre Sıfırla/)
    fireEvent.keyDown(document.activeElement, { key: 'Escape' })
    const local = await menuLabels('ali')
    expect(local.join('|')).toMatch(/Reset Password|Şifre Sıfırla/)
  })

  it('düzenleyicide rol seçici yalnız USER / TEAM_ADMIN sunar', async () => {
    renderUm({ globalAdmin: false })
    await openRowMenu('ali')
    fireEvent.click(await screen.findByText(/^Düzenle$|^Edit$/))
    fireEvent.mouseDown(await screen.findByLabelText(/^(Sistem Rolü|System Role)/))
    const opts = (await screen.findAllByRole('option')).map((o) => o.textContent)
    expect(opts).toEqual(['USER', 'TEAM_ADMIN'])
  })
})

// ── 2026-11-13 hata taraması: AD aramasındaki "Düzenle" — liste sayfasında olmayan kişi TAM satırla açılır ────────────────
describe('UserManager — AD aramasından "Düzenle"', () => {
  const FAR = {
    id: 99, username: 'UZAK1', display_name: 'Uzak Kişi Uzunadoğlu (Ödeme Sistemleri Uygulama Geliştirme)',
    email: 'uzak@example.com', system_role: 'TEAM_ADMIN', team_ids: [9], team_id: 9, active: true,
    auth_source: 'LDAP', title: 'Kıdemli Uzman', phone: '5551112233', manager_sicil: 'S42',
  }
  let directory = []
  beforeEach(() => {
    vi.clearAllMocks()
    directory = [FAR]
    // Liste sayfası FAR'ı İÇERMEZ (sunucu sayfalı); kullanıcı adı süzgeçli arama onu bulur
    api.admin.searchUsers.mockImplementation((p) => Promise.resolve(p?.field === 'username'
      ? { success: true, data: directory, total: directory.length, page: 0 }
      : { success: true, data: USERS, total: USERS.length, page: 0, active_admin_count: 2 }))
    api.admin.adUserSearch.mockResolvedValue({ success: true, results: [
      { dn: 'cn=99,dc=x', username: 'UZAK1', display_name: FAR.display_name, email: FAR.email, exists_locally: true, local_user_id: 99 },
    ] })
  })

  async function openEditFromAd() {
    await screen.findByText('ali')
    fireEvent.click(document.querySelector('[data-slot="aduser-open"]'))
    fireEvent.change(await waitFor(() => {
      const el = document.querySelector('[data-slot="aduser-search"]')
      if (!el) throw new Error('arama kutusu yok')
      return el
    }), { target: { value: 'uzak' } })
    await waitFor(() => expect(document.querySelector('[data-slot="aduser-edit-existing"]')).not.toBeNull())
    fireEvent.click(document.querySelector('[data-slot="aduser-edit-existing"]'))
  }

  it('düzenleyici kişinin TAM satırıyla açılır (rol / profil boş kurulmaz) — kimlik + kullanıcı adı süzgeciyle okunur', async () => {
    renderUm()
    await openEditFromAd()
    await waitFor(() => expect(document.querySelector('[data-slot="user-editor"][data-user-id="99"]')).not.toBeNull())
    expect(api.admin.searchUsers).toHaveBeenCalledWith(expect.objectContaining({ q: 'uzak1', field: 'username' }))
    expect(screen.getByDisplayValue('UZAK1')).toBeInTheDocument()
    expect(screen.getByDisplayValue('Kıdemli Uzman')).toBeInTheDocument()
    expect(document.querySelector('[data-slot="ued-incomplete"]')).toBeNull()
  })

  it('tam satır okunamazsa düzenleyici AÇILMAZ, hata bildirilir', async () => {
    directory = []
    renderUm()
    await openEditFromAd()
    await waitFor(() => expect(toastMock.error).toHaveBeenCalled())
    expect(document.querySelector('[data-slot="user-editor"]')).toBeNull()
    expect(api.admin.updateUser).not.toHaveBeenCalled()
  })
})
