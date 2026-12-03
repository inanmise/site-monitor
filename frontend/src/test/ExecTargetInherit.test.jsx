import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor, within } from './test-utils.jsx'
import { response, SETTINGS, TEAMS, TEAM_DETAIL } from './helpers/executiveFixtures.js'

// R1 (2026-12-03, rapor B3): yönetici özetinin erişilebilirlik hedefi açıkça yazılmamışsa kurum SLA hedefini devralır.
// Ekran: alan boş + yer tutucuda kurum hedefi + "boş = kurum hedefi" açıklaması; boş kayıt geçerli; eski sunucuda
// (alan yok) boş kabul edilmez ve eski açıklama kalır.
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  api: withApiFallback({
    executiveSummary: {
      get: vi.fn(), getSettings: vi.fn(), saveSettings: vi.fn(), sendTest: vi.fn(), runNow: vi.fn(), downloadPdf: vi.fn(),
      teams: vi.fn(), team: vi.fn(), saveTeam: vi.fn(), sendTeamTest: vi.fn(), runTeamNow: vi.fn(),
    },
  }),
}))
import { api } from '../api/client'
import { LANG_STORAGE_KEY } from '../i18n/dateLocale.js'
import ExecutiveSummaryPage from '../components/executive/ExecutiveSummaryPage.jsx'

const ex = () => api.executiveSummary

async function openDelivery() {
  const tab = await screen.findByRole('tab', { name: 'Alıcılar ve gönderim' })
  fireEvent.mouseDown(tab)
  return screen.findByRole('tabpanel', { name: 'Alıcılar ve gönderim' })
}

describe('Yönetici özeti hedefi — kurum SLA hedefini devralır (R1, B3)', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    window.history.replaceState({}, '', '/?tab=executive')
    try { localStorage.clear(); localStorage.setItem(LANG_STORAGE_KEY, 'tr') } catch { /* yok */ }
    ex().get.mockResolvedValue(response())
    ex().teams.mockResolvedValue({ success: true, data: TEAMS })
    ex().team.mockResolvedValue({ success: true, data: TEAM_DETAIL })
  })

  it('devralınan hedef: alan boş, yer tutucu kurum hedefi, açıklama söyler; açık değer yazılıp silinince boş gider', async () => {
    ex().getSettings.mockResolvedValue({ success: true, data: { ...SETTINGS, availability_target: 99.5,
      availability_target_inherited: true, sla_target: 99.5 } })
    ex().saveSettings.mockImplementation(async (body) => ({ success: true, data: { ...SETTINGS, ...body } }))
    render(<ExecutiveSummaryPage globalAdmin />)
    const panel = await openDelivery()
    const target = await within(panel).findByRole('textbox', { name: /Erişilebilirlik hedefi \(%\)/ })
    expect(target).toHaveValue('')
    expect(target.getAttribute('data-inherited')).toBe('true')
    expect(target.getAttribute('placeholder')).toBe('99.5')
    expect(within(panel).getByText(/kurum erişilebilirlik hedefi kullanılıyor \(şu an %99\.5/)).toBeInTheDocument()

    // açık değer → açıklama değişir, kayıt değeri gönderir
    fireEvent.change(target, { target: { value: '99,95' } })
    expect(target.getAttribute('data-inherited')).toBe('false')
    expect(within(panel).getByText(/Bu özete özel hedef/)).toBeInTheDocument()
    fireEvent.click(within(panel).getByRole('button', { name: 'Kaydet' }))
    await waitFor(() => expect(ex().saveSettings).toHaveBeenCalledWith({ availability_target: '99.95' }))
  })

  it('açık hedef silinince boş (= devral) kaydedilir; alan hatası çıkmaz', async () => {
    ex().getSettings.mockResolvedValue({ success: true, data: { ...SETTINGS, availability_target: 99.95,
      availability_target_inherited: false, sla_target: 99.9 } })
    ex().saveSettings.mockImplementation(async (body) => ({ success: true, data: { ...SETTINGS, ...body } }))
    render(<ExecutiveSummaryPage globalAdmin />)
    const panel = await openDelivery()
    const target = await within(panel).findByRole('textbox', { name: /Erişilebilirlik hedefi \(%\)/ })
    expect(target).toHaveValue('99.95')
    fireEvent.change(target, { target: { value: '' } })
    fireEvent.click(within(panel).getByRole('button', { name: 'Kaydet' }))
    await waitFor(() => expect(ex().saveSettings).toHaveBeenCalledWith({ availability_target: '' }))
  })

  it('eski sunucu (alan yok): boş hedef kabul edilmez, kayıt gitmez', async () => {
    ex().getSettings.mockResolvedValue({ success: true, data: SETTINGS })
    render(<ExecutiveSummaryPage globalAdmin />)
    const panel = await openDelivery()
    const target = await within(panel).findByRole('textbox', { name: /Erişilebilirlik hedefi \(%\)/ })
    expect(target).toHaveValue('99.9')
    expect(target.getAttribute('placeholder')).toBeNull()
    fireEvent.change(target, { target: { value: '' } })
    fireEvent.click(within(panel).getByRole('button', { name: 'Kaydet' }))
    expect(await within(panel).findByText('Hedef 90 ile 100 arasında bir yüzde olmalı (ör. 99,9).')).toBeInTheDocument()
    expect(ex().saveSettings).not.toHaveBeenCalled()
  })
})
