import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'
import { EN } from '../i18n/en.js'
import { restoreRealTimers } from './helpers/fakeTimers.js'

/**
 * Kişi yaşam döngüsü bileşenleri (Y2, 2026-12-03): ayrılma etkisi paneli (tek kişi kırmızı, okunamayan bölüm "etki yok"
 * DEĞİL, eski sunucu / yetkisiz / hata durumları), AD eşitlemesi kartı (yalnız global yönetici çalıştırır, deneme turu
 * onayı, eski sunucuda çizilmez), test postası (onay → adres adres sınıf; belirsiz sonuç "gönderildi" demez), ayrıcalıklı
 * erişim panosu (okunamayan bölüm adıyla, adlar kesilmez). Adlar gerçek uzunlukta.
 */
const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
const { confirmMock, alertMock } = vi.hoisted(() => ({ confirmMock: vi.fn(), alertMock: vi.fn() }))
vi.mock('../api/client', () => ({
  api: withApiFallback({
    admin: {
      userImpact: vi.fn(), adSync: vi.fn(), adSyncDrift: vi.fn(), adSyncRun: vi.fn(), teamTestMail: vi.fn(),
      privilegedAccess: vi.fn(), privilegedAccessCsv: vi.fn(), privilegedAccessJson: vi.fn(),
    },
    notificationGroups: { testMail: vi.fn() },
  }),
  formatDate: (s) => String(s ?? ''),
  formatDateOnly: (s) => String(s ?? ''),
  formatDateSec: (s) => String(s ?? ''),
}))
vi.mock('../components/ui/Dialog.jsx', () => ({
  useDialog: () => ({ showConfirm: confirmMock, showAlert: alertMock }),
  DialogProvider: ({ children }) => children,
}))
import { api } from '../api/client'
import UserImpactPanel from '../components/admin/userlife/UserImpactPanel.jsx'
import AdSyncCard from '../components/admin/userlife/AdSyncCard.jsx'
import PrivilegedAccessPanel from '../components/admin/userlife/PrivilegedAccessPanel.jsx'
import { useRecipientTestMail } from '../components/admin/userlife/RecipientTestMail.jsx'

const LONG_TEAM = 'Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi (Teknoloji / Kanal Yönetimi)'
const LONG_PERSON = 'Ayşegül Nur Karaosmanoğlu-Yıldırımtekin (Teknoloji Servis Yönetimi Bölüm Başkanı)'

beforeEach(() => {
  vi.clearAllMocks()
  localStorage.clear()
  localStorage.setItem('site-monitor-lang', 'en')
  window.history.replaceState({}, '', '/?tab=admin&g_tab=users')
  confirmMock.mockResolvedValue(true)
  alertMock.mockResolvedValue(true)
})

describe('UserImpactPanel', () => {
  it('tek kişi kalemleri önce ve kırmızı; okunamayan bölüm adıyla', async () => {
    api.admin.userImpact.mockResolvedValue({ success: true, data: {
      counts: { critical: 1, warning: 1, info: 0, hidden: 2 },
      unreadable: ['oncall'],
      items: [
        { category: 'ESCALATION_CONTACT', severity: 'warning', level: 'HIGH', team_name: LONG_TEAM },
        { category: 'TEAM_LEADER', severity: 'critical', team_name: LONG_TEAM },
      ],
    } })
    render(<UserImpactPanel userId="u-1" context="deactivate" />)
    const panel = await waitFor(() => {
      const p = document.querySelector('[data-slot="user-impact"][data-state="ok"]')
      expect(p).toBeTruthy()
      return p
    })
    expect(panel.getAttribute('data-tone')).toBe('danger')
    const items = [...panel.querySelectorAll('[data-slot="user-impact-item"]')]
    expect(items.map((i) => i.getAttribute('data-severity'))).toEqual(['critical', 'warning'])
    expect(items[0].textContent).toContain(LONG_TEAM)
    expect(panel.querySelector('[data-slot="user-impact-hidden"]').textContent).toContain('2')
    expect(panel.querySelector('[data-slot="user-impact-unreadable"]').textContent).toContain(EN['uimp.section.oncall'])
    expect(api.admin.userImpact).toHaveBeenCalledWith('u-1')
  })

  it('hiç kalem yok ama okunamayan bölüm var → kısmi, "etki yok" denmez', async () => {
    api.admin.userImpact.mockResolvedValue({ success: true, data: { counts: {}, unreadable: ['groups'], items: [] } })
    render(<UserImpactPanel userId="u-1" />)
    await waitFor(() => expect(document.querySelector('[data-slot="user-impact"]').getAttribute('data-tone')).toBe('partial'))
    expect(screen.queryByText(EN['uimp.head.clear'])).toBeNull()
    expect(screen.getByText(EN['uimp.head.partial'])).toBeTruthy()
  })

  it('eski sunucu / yetkisiz / hata durumları — hata yeniden dener', async () => {
    api.admin.userImpact.mockResolvedValueOnce({ success: false, status: 404 })
    const { unmount } = render(<UserImpactPanel userId="u-1" />)
    await waitFor(() => expect(document.querySelector('[data-slot="user-impact"]').getAttribute('data-state')).toBe('unsupported'))
    unmount()

    api.admin.userImpact.mockResolvedValueOnce({ success: false, status: 403 })
    const second = render(<UserImpactPanel userId="u-1" />)
    await waitFor(() => expect(document.querySelector('[data-slot="user-impact"]').getAttribute('data-state')).toBe('forbidden'))
    second.unmount()

    api.admin.userImpact.mockRejectedValueOnce(new Error('ağ'))
    api.admin.userImpact.mockResolvedValueOnce({ success: true, data: { counts: {}, unreadable: [], items: [] } })
    render(<UserImpactPanel userId="u-1" context="delete" />)
    const retry = await screen.findByRole('button', { name: new RegExp(EN['uimp.retry']) })
    fireEvent.click(retry)
    await waitFor(() => expect(document.querySelector('[data-slot="user-impact"]').getAttribute('data-tone')).toBe('clear'))
    expect(screen.getByText(EN['uimp.footDelete'])).toBeTruthy()
  })
})

describe('AdSyncCard', () => {
  const STATUS = {
    available: true, enabled: true, cron: '0 30 2 * * *', next_fire: '2026-12-03T23:30:00', max_pct: 10, max_min: 5,
    ldap_configured: true, running: false, can_run: true, runs_error: false,
    runs: [{ id: 3, status: 'DONE', outcome: 'OK', deactivated: 1, started_at: '2026-12-02T23:30:00' }],
    last: { id: 3, status: 'DONE', outcome: 'OK', deactivated: 1, finished_at: '2026-12-02T23:31:00',
      people: [{ user_id: 'u-9', username: 'N60146', name: LONG_PERSON, reason: 'DISABLED' }], people_total: 1 },
  }

  it('global yönetici: durum + deneme turu onayla başlar', async () => {
    api.admin.adSync.mockResolvedValue({ success: true, data: STATUS })
    api.admin.adSyncDrift.mockResolvedValue({ success: true, data: { available: true, run_at: '2026-12-02T23:31:00',
      rows: [{ id: 'u-3', username: 'N3', display_name: LONG_PERSON, fields: ['email', 'title'] }] } })
    api.admin.adSyncRun.mockResolvedValue({ success: true, data: { started: true, dry_run: true } })
    render(<AdSyncCard globalViewer />)
    const card = await waitFor(() => {
      const c = document.querySelector('[data-slot="adsync-card"][data-state="ok"]')
      expect(c).toBeTruthy()
      return c
    })
    fireEvent.click(card.querySelector('[data-slot="adsync-toggle"]'))
    const dry = await waitFor(() => {
      const b = document.querySelector('[data-slot="adsync-dry"]')
      expect(b).toBeTruthy()
      return b
    })
    fireEvent.click(dry)
    await waitFor(() => expect(api.admin.adSyncRun).toHaveBeenCalledWith(true))
    expect(confirmMock).toHaveBeenCalledWith(expect.objectContaining({ title: EN['adsync.dryTitle'] }))
    fireEvent.click(document.querySelector('[data-slot="adsync-drift-toggle"]'))
    const row = document.querySelector('[data-slot="adsync-drift-row"]')
    expect(row.textContent).toContain(LONG_PERSON)
    expect(row.textContent).toContain(EN['adsync.field.email'])
  })

  it('onay vazgeçilirse istek gitmez; çalıştırma yalnız can_run ile', async () => {
    confirmMock.mockResolvedValue(false)
    api.admin.adSync.mockResolvedValue({ success: true, data: STATUS })
    api.admin.adSyncDrift.mockResolvedValue({ success: true, data: { available: false, rows: [] } })
    window.history.replaceState({}, '', '/?tab=admin&g_tab=users&g_adsync=1')
    const { unmount } = render(<AdSyncCard globalViewer />)
    const run = await waitFor(() => {
      const b = document.querySelector('[data-slot="adsync-run"]')
      expect(b).toBeTruthy()
      return b
    })
    fireEvent.click(run)
    await waitFor(() => expect(confirmMock).toHaveBeenCalled())
    expect(api.admin.adSyncRun).not.toHaveBeenCalled()
    unmount()

    api.admin.adSync.mockResolvedValue({ success: true, data: { ...STATUS, can_run: false } })
    render(<AdSyncCard globalViewer />)
    await waitFor(() => expect(document.querySelector('[data-slot="adsync-card"][data-state="ok"]')).toBeTruthy())
    expect(document.querySelector('[data-slot="adsync-run"]')).toBeNull()
  })

  it('çalıştırma isteği ağ hatasıyla fırlarsa "sonuç bilinmiyor" der (işlenmeyen ret yok); durum yeniden okunur', async () => {
    api.admin.adSync.mockResolvedValue({ success: true, data: STATUS })
    api.admin.adSyncDrift.mockResolvedValue({ success: true, data: { available: false, rows: [] } })
    api.admin.adSyncRun.mockRejectedValue(Object.assign(new Error('Failed to fetch'), { errorInfo: { status: 0, code: 'NETWORK_ERROR' } }))
    window.history.replaceState({}, '', '/?tab=admin&g_tab=users&g_adsync=1')
    render(<AdSyncCard globalViewer />)
    const run = await waitFor(() => {
      const b = document.querySelector('[data-slot="adsync-run"]')
      expect(b).toBeTruthy()
      return b
    })
    const reads = api.admin.adSync.mock.calls.length
    fireEvent.click(run)
    expect(await screen.findByText(EN['adsync.runUnsure'])).toBeInTheDocument()
    expect(screen.queryByText(EN['adsync.runFailed'])).toBeNull()
    await waitFor(() => expect(document.querySelector('[data-slot="adsync-run"]')).not.toBeDisabled())
    await waitFor(() => expect(api.admin.adSync.mock.calls.length).toBeGreaterThan(reads), { timeout: 3000 })
  })

  it('504 yanıtı da "sonuç bilinmiyor"; kart kalkınca gecikmeli yeniden okuma çalışmaz', async () => {
    vi.useFakeTimers({ shouldAdvanceTime: true })
    try {
      api.admin.adSync.mockResolvedValue({ success: true, data: STATUS })
      api.admin.adSyncDrift.mockResolvedValue({ success: true, data: { available: false, rows: [] } })
      api.admin.adSyncRun.mockResolvedValue({ success: false, status: 504 })
      window.history.replaceState({}, '', '/?tab=admin&g_tab=users&g_adsync=1')
      const { unmount } = render(<AdSyncCard globalViewer />)
      const run = await waitFor(() => {
        const b = document.querySelector('[data-slot="adsync-run"]')
        expect(b).toBeTruthy()
        return b
      })
      fireEvent.click(run)
      expect(await screen.findByText(EN['adsync.runUnsure'])).toBeInTheDocument()
      const reads = api.admin.adSync.mock.calls.length
      unmount()
      vi.advanceTimersByTime(2000)
      expect(api.admin.adSync.mock.calls.length).toBe(reads)
    } finally {
      restoreRealTimers()
    }
  })

  it('görücü olmayan yalnız alan farkını okur; eski sunucuda kart hiç çizilmez', async () => {
    api.admin.adSyncDrift.mockResolvedValue({ success: true, data: { available: false, rows: [] } })
    const { unmount } = render(<AdSyncCard globalViewer={false} />)
    await waitFor(() => expect(document.querySelector('[data-slot="adsync-card"]')).toBeTruthy())
    expect(api.admin.adSync).not.toHaveBeenCalled()
    unmount()

    api.admin.adSync.mockResolvedValue({ success: false, status: 404 })
    api.admin.adSyncDrift.mockResolvedValue({ success: false, status: 404 })
    render(<AdSyncCard globalViewer />)
    await waitFor(() => expect(api.admin.adSyncDrift).toHaveBeenCalled())
    await new Promise((r) => setTimeout(r, 20))
    expect(document.querySelector('[data-slot="adsync-card"]')).toBeNull()
  })
})

function TestHarness({ target }) {
  const run = useRecipientTestMail()
  return <button type="button" onClick={() => run(target)}>go</button>
}

describe('test postası', () => {
  it('onay → adres adres sonuç; ham SMTP metni gösterilmez', async () => {
    api.notificationGroups.testMail.mockResolvedValue({ success: true, data: {
      ok: false, untested: 0, counts: { accepted: 1, queued: 0, rejected: 1, inactive: 0, disabled: 0, invalid: 0 },
      results: [{ address: 'noc@x.com', result: 'accepted' }, { address: 'eski@x.com', result: 'rejected' }],
    } })
    render(<TestHarness target={{ kind: 'group', id: 4, name: LONG_TEAM, count: 2 }} />)
    fireEvent.click(screen.getByText('go'))
    await waitFor(() => expect(alertMock).toHaveBeenCalled())
    expect(confirmMock.mock.calls[0][0].message).toContain(LONG_TEAM)
    expect(api.notificationGroups.testMail).toHaveBeenCalledWith(4)
    const arg = alertMock.mock.calls[0][0]
    expect(arg.title).toBe(EN['rtest.doneProblem'])
    render(arg.body)
    const rows = [...document.querySelectorAll('[data-slot="recipient-test-row"]')]
    expect(rows.map((r) => r.getAttribute('data-result'))).toEqual(['accepted', 'rejected'])
    expect(rows[1].textContent).toContain(EN['rtest.cls.rejected'])
  })

  it('belirsiz sonuç (ağ / zaman aşımı) "gönderildi" demez; vazgeçince istek yok', async () => {
    api.admin.teamTestMail.mockResolvedValue({ success: false, status: 0, code: 'REQUEST_TIMEOUT' })
    render(<TestHarness target={{ kind: 'team', id: 9, name: 'Ödeme', count: 1 }} />)
    fireEvent.click(screen.getByText('go'))
    await waitFor(() => expect(screen.getByText(EN['rtest.unsure'])).toBeTruthy())
    expect(alertMock).not.toHaveBeenCalled()

    confirmMock.mockResolvedValue(false)
    fireEvent.click(screen.getByText('go'))
    await waitFor(() => expect(confirmMock).toHaveBeenCalledTimes(2))
    expect(api.admin.teamTestMail).toHaveBeenCalledTimes(1)
  })
})

describe('PrivilegedAccessPanel', () => {
  it('bölümler, okunamayan bölüm adıyla, adlar kesilmez', async () => {
    api.admin.privilegedAccess.mockResolvedValue({ success: true, data: {
      generated_at: '2026-12-03T08:00:00',
      counts: { global_admins: 1, scoped_admins: 1, write_grants: 1, never_logged_in: 1 },
      unreadable: ['noc_operators'],
      sections: {
        global_admins: [{ user_id: 1, username: 'admin', display_name: 'Kurulum Yöneticisi', system_role: 'ADMIN', auth_source: 'LOCAL', active: true, never_logged_in: true, all_teams: true }],
        scoped_admins: [{ user_id: 'u-2', username: 'N60146', display_name: LONG_PERSON, system_role: 'ADMIN', auth_source: 'LDAP', active: true,
          last_login_at: '2026-12-01T08:00:00', teams: [{ team_id: 1, team_name: LONG_TEAM }] }],
        write_grants: [{ owner_team_name: LONG_TEAM, grantee_team_name: 'Kart', level: 'EDIT', expires_at: null, permanent: true }],
      },
    } })
    render(<PrivilegedAccessPanel />)
    await waitFor(() => expect(document.querySelector('[data-slot="priv-panel"][data-state="ok"]')).toBeTruthy())
    expect(document.querySelector('[data-slot="priv-unreadable"]').textContent).toContain(EN['priv.sec.noc_operators'])
    expect(document.body.textContent).toContain(LONG_PERSON)
    expect(document.body.textContent).toContain(LONG_TEAM)
    for (const el of document.querySelectorAll('[data-slot="priv-row"] *')) {
      expect(el.className || '').not.toMatch(/\btruncate\b/)
    }
  })

  it('yetkisiz ve hata durumları', async () => {
    api.admin.privilegedAccess.mockResolvedValue({ success: false, status: 403 })
    const { unmount } = render(<PrivilegedAccessPanel />)
    await waitFor(() => expect(document.querySelector('[data-slot="priv-panel"]').getAttribute('data-state')).toBe('forbidden'))
    unmount()
    api.admin.privilegedAccess.mockResolvedValue({ success: false, status: 500 })
    render(<PrivilegedAccessPanel />)
    await waitFor(() => expect(document.querySelector('[data-slot="priv-panel"]').getAttribute('data-state')).toBe('failed'))
  })
})
