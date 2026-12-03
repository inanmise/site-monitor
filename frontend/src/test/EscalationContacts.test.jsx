import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from '@testing-library/react'
import { LangProvider } from '../i18n/index.jsx'
import { pressMenuTrigger } from './helpers/dropdownMenu.js'

/**
 * ALARM KİME GİDİYOR — bu ekran eskalasyon kontaklarını yönetir ve buraya kadar SIFIR testi vardı.
 * Sessiz bozulma senaryosu net: bir kontak yanlışlıkla silinir ya da pasife çekilirse KRİTİK alarm
 * kimseye ulaşmaz ve hiçbir hata görünmez — kimse fark etmez. Bu yüzden burada odak:
 *  - silme ONAY istiyor mu, iptalde istek gitmiyor mu,
 *  - kaydetme payload'ı doğru mu (özellikle team_id/user_id sayıya çevrimi ve webhook alanları),
 *  - sunucu reddinde ekran "kaydedildi" demiyor mu.
 */
const confirmMock = vi.fn(() => Promise.resolve(true))
const toastMock = { success: vi.fn(), error: vi.fn(), info: vi.fn() }

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))

vi.mock('../api/client', () => ({
  formatDate: (s) => String(s ?? ''),
  api: withApiFallback({ admin: {
    getContacts: vi.fn(),
    getUsers: vi.fn(),
    getTeams: vi.fn(),
    addContact: vi.fn(),
    updateContact: vi.fn(),
    deleteContact: vi.fn(),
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
import EscalationContacts from '../components/admin/EscalationContacts.jsx'

const CONTACTS = [
  { id: 1, user_id: 7, name: 'Ali V', email: 'ali@example.com', role: 'PO',
    min_alert_level: 'WARNING', active: true, team_id: 5, team_name: 'SY-A' },
  { id: 2, user_id: 8, name: 'Ayse Y', email: 'ayse@example.com', role: 'MANAGER',
    min_alert_level: 'CRITICAL', active: true, team_id: 5, team_name: 'SY-A' },
]
const USERS = [
  { id: 7, username: 'ali', display_name: 'Ali V', email: 'ali@example.com', active: true },
  { id: 8, username: 'ayakut',   display_name: 'Ayse Y', email: 'ayse@example.com', active: true },
]

const renderEc = () => render(<LangProvider><EscalationContacts systemRole="ADMIN" /></LangProvider>)

describe('EscalationContacts', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    confirmMock.mockResolvedValue(true)
    api.admin.getContacts.mockResolvedValue({ success: true, data: CONTACTS })
    api.admin.getUsers.mockResolvedValue({ success: true, data: USERS })
    api.admin.getTeams.mockResolvedValue({ success: true, data: [{ id: 5, name: 'SY-A' }] })
    api.admin.deleteContact.mockResolvedValue({ success: true })
    api.admin.addContact.mockResolvedValue({ success: true, data: {} })
    api.admin.updateContact.mockResolvedValue({ success: true, data: {} })
  })

  it('kontak listesini basar', async () => {
    renderEc()
    expect(await screen.findByText('Ali V')).toBeInTheDocument()
    expect(screen.getByText('Ayse Y')).toBeInTheDocument()
  })

  it('SİLME onay ister; iptal edilirse kontak SİLİNMEZ (alarm sessizce susmasın)', async () => {
    confirmMock.mockResolvedValue(false)
    renderEc()
    await screen.findByText('Ali V')

    const kebabs = screen.getAllByRole('button', { name: /actions|işlem/i })
    pressMenuTrigger(kebabs[0])
    fireEvent.click(await screen.findByText(/^Delete$|^Sil$/i))

    await waitFor(() => expect(confirmMock).toHaveBeenCalled())
    expect(api.admin.deleteContact).not.toHaveBeenCalled()
  })

  it('silme onaylanınca DOĞRU id ile silinir ve liste yeniden yüklenir', async () => {
    renderEc()
    await screen.findByText('Ali V')

    const kebabs = screen.getAllByRole('button', { name: /actions|işlem/i })
    pressMenuTrigger(kebabs[1])                     // ikinci satır → id=2
    fireEvent.click(await screen.findByText(/^Delete$|^Sil$/i))

    await waitFor(() => expect(api.admin.deleteContact).toHaveBeenCalledWith(2))
    await waitFor(() => expect(api.admin.getContacts).toHaveBeenCalledTimes(2))
  })

  it('silme sunucuda başarısız olursa hata bildirilir (sessizce başarılı sayılmaz)', async () => {
    api.admin.deleteContact.mockResolvedValue({ success: false, error: 'son kontak silinemez' })
    renderEc()
    await screen.findByText('Ali V')

    pressMenuTrigger(screen.getAllByRole('button', { name: /actions|işlem/i })[0])
    fireEvent.click(await screen.findByText(/^Delete$|^Sil$/i))

    await waitFor(() => expect(toastMock.error).toHaveBeenCalled())
    expect(toastMock.success).not.toHaveBeenCalled()
  })

  it('düzenleme kaydı YALNIZ değişen alanları doğru id ile gönderir (2026-11-13 hata taraması: toplu işlem geri alınmasın)', async () => {
    renderEc()
    await screen.findByText('Ali V')

    pressMenuTrigger(screen.getAllByRole('button', { name: /actions|işlem/i })[0])
    fireEvent.click(await screen.findByText(/^Edit$|^Düzenle$/i))
    fireEvent.change(await screen.findByLabelText(/Webhook URL/i), { target: { value: 'https://hooks.example.com/yeni' } })
    fireEvent.click(screen.getByRole('checkbox', { name: /^Active$|^Aktif$/ }))
    fireEvent.click(await screen.findByRole('button', { name: /^Save$|^Kaydet$/i }))

    await waitFor(() => expect(api.admin.updateContact).toHaveBeenCalled())
    const [id, payload] = api.admin.updateContact.mock.calls[0]
    expect(id).toBe(1)
    // Açık formun bayat aktiflik / seviye / takım / bağ değerleri GİTMEZ (sunucu gönderilmeyen alana dokunmaz)
    expect(payload).toEqual({ webhook_url: 'https://hooks.example.com/yeni', active: false })
    expect(api.admin.addContact).not.toHaveBeenCalled()   // düzenleme create'e düşmemeli
  })

  it('değişiklik yoksa düzenleme isteği HİÇ gitmez, pencere kapanır', async () => {
    renderEc()
    await screen.findByText('Ali V')
    pressMenuTrigger(screen.getAllByRole('button', { name: /actions|işlem/i })[0])
    fireEvent.click(await screen.findByText(/^Edit$|^Düzenle$/i))
    fireEvent.click(await screen.findByRole('button', { name: /^Save$|^Kaydet$/i }))
    await waitFor(() => expect(screen.queryByRole('button', { name: /^Save$|^Kaydet$/i })).toBeNull())
    expect(api.admin.updateContact).not.toHaveBeenCalled()
  })

  it('kaydetme sunucuda reddedilirse modal KAPANMAZ ve liste yeniden yüklenmez', async () => {
    api.admin.updateContact.mockResolvedValue({ success: false, error: 'çakışma' })
    renderEc()
    await screen.findByText('Ali V')

    pressMenuTrigger(screen.getAllByRole('button', { name: /actions|işlem/i })[0])
    fireEvent.click(await screen.findByText(/^Edit$|^Düzenle$/i))
    fireEvent.change(await screen.findByLabelText(/Webhook URL/i), { target: { value: 'https://hooks.example.com/yeni' } })
    const saveBtn = await screen.findByRole('button', { name: /^Save$|^Kaydet$/i })
    fireEvent.click(saveBtn)

    await waitFor(() => expect(api.admin.updateContact).toHaveBeenCalled())
    expect(screen.queryByRole('button', { name: /^Save$|^Kaydet$/i })).toBeInTheDocument()
    expect(api.admin.getContacts).toHaveBeenCalledTimes(1)   // yeniden yükleme YOK
  })

  it('"Kim bilgilendirilir?" simülatörü artık bu sayfada DEĞİL (2026-09-27, ayrı sekme)', async () => {
    renderEc()
    await screen.findByText('Ali V')
    expect(screen.queryByTestId('recipient-sim')).toBeNull()
    expect(document.querySelector('[data-slot="who-notified"]')).toBeNull()
    expect(screen.queryByRole('button', { name: /Open simulator|Simülatörü aç/ })).toBeNull()
    // Bağlantı yalnız sekmeye geçiş verildiğinde çizilir
    expect(screen.queryByRole('button', { name: 'Test who gets notified' })).toBeNull()
  })

  it('başlıktaki "Test who gets notified" bağlantısı sekmeye geçer; yöneticide seçili takım süzgeci taşınır', async () => {
    window.history.replaceState(null, '', '/?tab=admin&g_tab=contacts&g_team=5')
    const onOpenSimulator = vi.fn()
    render(<LangProvider><EscalationContacts systemRole="ADMIN" onOpenSimulator={onOpenSimulator} /></LangProvider>)
    await screen.findByText('Ali V')
    fireEvent.click(screen.getByRole('button', { name: 'Test who gets notified' }))
    expect(onOpenSimulator).toHaveBeenCalledWith({ g_team: '5' })
    window.history.replaceState(null, '', '/')
  })

  it('yönetici olmayan: bağlantı takım süzgecini TAŞIMAZ (o rolde süzgeç denetimi görünmüyor)', async () => {
    window.history.replaceState(null, '', '/?tab=admin&g_tab=contacts&g_team=5')
    const onOpenSimulator = vi.fn()
    render(<LangProvider><EscalationContacts systemRole="TEAM_ADMIN" onOpenSimulator={onOpenSimulator} /></LangProvider>)
    await screen.findByText('Ali V')
    fireEvent.click(screen.getByRole('button', { name: 'Test who gets notified' }))
    expect(onOpenSimulator).toHaveBeenCalledWith(undefined)
    window.history.replaceState(null, '', '/')
  })

  // 2026-09-28 prod hatası: kontaksız takımın alarmı başka takımların müdürlerine gidiyordu. Kural: eskalasyon kişisi
  // yalnız KENDİ takımının alarmını alır → takımsız kişi hiçbir bildirim almaz; ekran bunu söyler.
  it('takımsız (eski veri) kişi "bildirim almaz" rozetiyle görünür; takımlı kişide rozet yok', async () => {
    api.admin.getContacts.mockResolvedValue({ success: true, data: [...CONTACTS,
      { id: 3, user_id: 8, name: 'Eski Kisi', email: 'eski@example.com', role: 'MANAGER', min_alert_level: 'HIGH', active: true, team_id: null }] })
    render(<LangProvider><EscalationContacts systemRole="ADMIN" teams={[{ id: 5, name: 'SY-A' }]} /></LangProvider>)
    const row = (await screen.findByText('Eski Kisi')).closest('tr')
    const badges = within(row).getAllByText(/^(No team — gets no notifications|Takıma atanmamış — bildirim almaz)$/)
    expect(badges.length).toBeGreaterThan(0)   // takım sütunu + telefonda ad hücresi
    const aliRow = screen.getByText('Ali V').closest('tr')
    expect(within(aliRow).queryByText(/^(No team — gets no notifications|Takıma atanmamış — bildirim almaz)$/)).toBeNull()
    expect(within(aliRow).getByText('SY-A')).toBeInTheDocument()
  })

  it('yönetici yeni kişi eklerken takım ÖNCEDEN seçilmez; takım seçilmeden Kaydet kapalı, seçilince doğru takım gider', async () => {
    const TEAMS = [{ id: 5, name: 'SY-A' }, { id: 6, name: 'SY-B' }]
    render(<LangProvider><EscalationContacts systemRole="ADMIN" teams={TEAMS} /></LangProvider>)
    await screen.findByText('Ali V')
    fireEvent.click(screen.getByRole('button', { name: /^(Add Contact|Kişi Ekle)$/ }))
    const userBox = await screen.findByRole('combobox', { name: /^(User|Kullanıcı)/ })
    fireEvent.mouseDown(userBox)
    fireEvent.mouseDown(await screen.findByRole('option', { name: /Ali V/ }))
    await waitFor(() => expect(userBox).toHaveTextContent('Ali V'))
    const teamBox = screen.getByRole('combobox', { name: /^(Team|Takım)/ })
    expect(teamBox).toHaveTextContent(/Choose a team|Takım seçin/)   // önceden seçili takım YOK
    const save = screen.getByRole('button', { name: /^(Save|Kaydet)$/ })
    expect(save).toBeDisabled()   // takım seçilmedi → ilk takıma sessizce yazılmaz
    fireEvent.mouseDown(teamBox)
    fireEvent.mouseDown(await screen.findByRole('option', { name: 'SY-B' }))
    await waitFor(() => expect(teamBox).toHaveTextContent('SY-B'))
    expect(save).toBeEnabled()
    fireEvent.click(save)
    await waitFor(() => expect(api.admin.addContact).toHaveBeenCalled())
    expect(api.admin.addContact.mock.calls[0][0]).toMatchObject({ user_id: 7, team_id: 6 })
  })

  it('boş liste çökmez (API data:null döndürse bile)', async () => {
    api.admin.getContacts.mockResolvedValue({ success: true, data: [] })
    api.admin.getUsers.mockResolvedValue({ success: true, data: null })
    renderEc()

    await waitFor(() => expect(api.admin.getContacts).toHaveBeenCalled())
    expect(screen.queryByText('Ali V')).toBeNull()
  })

  it('İ3 §3: Workflows (Power Automate) adresi yazılınca Adaptive Card önerisi çıkar; "Workflows biçimini seç" türü değiştirir ve kayda gider', async () => {
    renderEc()
    await screen.findByText('Ali V')
    pressMenuTrigger(screen.getAllByRole('button', { name: /actions|işlem/i })[0])
    fireEvent.click(await screen.findByText(/^Edit$|^Düzenle$/i))
    const url = await screen.findByLabelText(/Webhook URL/i)
    expect(document.querySelector('[data-slot="ec-workflow-hint"]')).toBeNull()
    fireEvent.change(url, { target: { value: 'https://prod-12.westeurope.logic.azure.com:443/workflows/abc/triggers/manual/paths/invoke' } })
    const hint = await waitFor(() => {
      const h = document.querySelector('[data-slot="ec-workflow-hint"]')
      expect(h).not.toBeNull()
      return h
    })
    fireEvent.click(within(hint).getByRole('button', { name: /Workflows/ }))
    expect(document.querySelector('[data-slot="ec-workflow-hint"]')).toBeNull()
    fireEvent.click(await screen.findByRole('button', { name: /^Save$|^Kaydet$/i }))
    await waitFor(() => expect(api.admin.updateContact).toHaveBeenCalled())
    expect(api.admin.updateContact.mock.calls[0][1]).toMatchObject({ webhook_type: 'TEAMS_WORKFLOW' })
  })

  it('İ3 §3: webhook testi 202 → bilgi bildirimi (başarı DEĞİL)', async () => {
    api.admin.getContacts.mockResolvedValue({ success: true, data: [{ ...CONTACTS[0], webhook_url: 'https://prod-1.westeurope.logic.azure.com/w', webhook_type: 'TEAMS_WORKFLOW' }] })
    api.admin.testContactWebhook = vi.fn().mockResolvedValue({ success: true, data: { status: 'ACCEPTED', accepted: true, target: 'prod-1…' } })
    renderEc()
    await screen.findByText('Ali V')
    pressMenuTrigger(screen.getAllByRole('button', { name: /actions|işlem/i })[0])
    fireEvent.click(await screen.findByText(/webhook/i, { selector: '[role="menuitem"], [role="menuitem"] *' }))
    await waitFor(() => expect(toastMock.info).toHaveBeenCalled())
    expect(toastMock.success).not.toHaveBeenCalled()
    expect(toastMock.info.mock.calls[0][0]).toMatch(/202/)
  })
})
