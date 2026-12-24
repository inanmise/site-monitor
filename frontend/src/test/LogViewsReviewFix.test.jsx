import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, fireEvent, waitFor } from './test-utils.jsx'

// İnceleme 2026-12-24 (Sistem Sağlığı, bulgu 7 + 15): SMTP / push gönderim günlüklerinde
//  - ilk okuma düşerse "kayıt yok" yerine hata + yeniden dene,
//  - süzgeç değişip okuma düşerse ÖNCEKİ süzgecin satırları kalmaz,
//  - aynı sorgunun sessiz tazelemesi düşerse son veri (uyarı bandıyla) kalır,
//  - CSV ortak downloadBlob ile iner; tarayıcı başlatmazsa başarı değil hata toast'ı.

vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({ canView: () => true, canEdit: () => true, canExecute: () => true, perms: {} }),
}))
vi.mock('../components/ui/TeamDirectory.jsx', () => ({
  TeamDirectoryProvider: ({ children }) => children,
  useTeamDirectory: () => ({ byId: new Map(), byName: new Map(), ready: true }),
}))
vi.mock('recharts', () => ({
  ResponsiveContainer: ({ children }) => <div data-testid="chart">{children}</div>,
  BarChart: ({ children, data }) => <div data-testid="barchart">{data?.length ?? 0} kova{children}</div>,
  Bar: () => null, XAxis: () => null, YAxis: () => null, CartesianGrid: () => null, Tooltip: () => null,
  Legend: () => null,
}))
const { smtpLog, pushLog, dl } = vi.hoisted(() => ({
  smtpLog: { search: vi.fn(), summary: vi.fn(), export: vi.fn(), detail: vi.fn(), resend: vi.fn() },
  pushLog: { search: vi.fn(), summary: vi.fn(), export: vi.fn(), detail: vi.fn(), requeue: vi.fn() },
  dl: { downloadBlob: vi.fn(() => true) },
}))
vi.mock('../api/client', () => ({
  formatDate: (s) => (s ? String(s).replace('T', ' ').slice(0, 16) : ''),
  api: { admin: { smtpLog, pushLog } },
}))
vi.mock('../utils/csvExport.js', async (orig) => ({ ...(await orig()), downloadBlob: (...a) => dl.downloadBlob(...a) }))

import SmtpLogView from '../components/admin/SmtpLogView.jsx'
import PushLogView from '../components/admin/PushLogView.jsx'

const SMTP_SUMMARY = {
  from: '2026-09-12T12:00:00', to: null, granularity: 'day',
  kpi: { total: 3, sent: 1, failed: 2, skipped: 0, queued: 0, success_rate: 33.3, failed_recipients: 2 },
  timeline: [{ bucket: '2026-09-19', sent: 1, failed: 2, skipped: 0 }],
  teams: [{ team_id: 1, team_name: 'Takım A', total: 3, sent: 1, failed: 2, skipped: 0, success_rate: 33.3 }],
  error_classes: [{ error_class: 'AUTH', count: 2 }], triggers: [{ trigger: 'INITIAL', count: 3 }],
  top_recipients: [], top_domains: [],
}
const SMTP_ROWS = [
  { id: 5, sent_at: '2026-09-19T11:59:00', recipient_email: 'admin@example.com', subject: 'Eski süzgeç satırı', kind: 'FAILED', error: '535 Authentication failed', error_class: 'AUTH', trigger: 'INITIAL' },
  { id: 1, sent_at: '2026-09-19T11:55:00', recipient_email: 'ops@example.com', subject: 'Gönderildi', kind: 'SENT', error: '', trigger: 'INITIAL' },
]
const PUSH_SUMMARY = {
  granularity: 'day',
  kpi: { total: 2, sent: 1, failed: 1, pending: 0, blocked: 0, skipped: 0, success_rate: 50, failed_users: 1 },
  timeline: [{ bucket: '2026-09-19', sent: 1, failed: 1, pending: 0, skipped: 0 }],
  teams: [], error_classes: [], top_users: [], top_monitors: [], levels: [], triggers: [{ trigger: 'INITIAL', count: 2 }],
}
const PUSH_ROWS = [
  { id: 2, trigger: 'INITIAL', monitor_type: 'HTTP', monitor_name: 'eski-satir', alert_level: 'CRITICAL', username: 'u2', status: 'FAILED', error: 'Önceki süzgeç hatası', at: '2026-09-19T11:54:00', kind: 'FAILED' },
  { id: 1, trigger: 'INITIAL', monitor_type: 'HTTP', monitor_name: 'api', alert_level: 'CRITICAL', username: 'u1', status: 'SENT', at: '2026-09-19T11:55:00', kind: 'SENT' },
]
const noRecords = /Filtreyle eşleşen kayıt bulunamadı|No records match the filter|hiç (push )?gönderim(i)? yok|Nothing was sent|No push deliveries/
const silentTick = () => document.dispatchEvent(new Event('visibilitychange'))

describe('SmtpLogView — inceleme 2026-12-24', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    dl.downloadBlob.mockImplementation(() => true)
    window.history.replaceState({}, '', '/?tab=health&view=smtp')
    smtpLog.summary.mockResolvedValue({ success: true, data: SMTP_SUMMARY })
    smtpLog.search.mockResolvedValue({ success: true, data: SMTP_ROWS, total: 2 })
    smtpLog.export.mockResolvedValue({ success: true, data: SMTP_ROWS, count: 2, capped: false })
  })

  it('ilk okuma düşerse "kayıt yok" çizilmez: hata bloğu + yeniden dene, kırılımlar "okunamadı"', async () => {
    smtpLog.summary.mockResolvedValueOnce({ success: false, error: 'sunucu yanıt vermedi' })
    render(<SmtpLogView globalAdmin onBack={() => {}} />)
    expect(await screen.findByText(/Gönderim günlüğü okunamadı|The delivery log could not be read/i)).toBeInTheDocument()
    expect(screen.queryByText(noRecords)).toBeNull()
    expect(screen.getAllByText(/^(Okunamadı|Could not be read)/).length).toBeGreaterThan(0)
    const retry = document.querySelector('[data-slot="sml-retry"]')
    expect(retry).not.toBeNull()
    expect(retry.className).toMatch(/pointer-coarse:h-10/)
    fireEvent.click(retry)
    await screen.findByText('Eski süzgeç satırı')
    expect(document.querySelector('[data-slot="sml-retry"]')).toBeNull()
  })

  it('süzgeç değişip okuma düşerse önceki süzgecin satırları kalmaz', async () => {
    render(<SmtpLogView globalAdmin onBack={() => {}} />)
    await screen.findByText('Eski süzgeç satırı')
    smtpLog.search.mockResolvedValue({ success: false, error: 'arama düştü' })
    fireEvent.click(screen.getByRole('button', { name: /2\s*Başarısız|2\s*Failed/ }))
    await waitFor(() => expect(smtpLog.search).toHaveBeenLastCalledWith(expect.objectContaining({ status: 'FAILED' })))
    await screen.findByText(/Gönderim günlüğü okunamadı|The delivery log could not be read/i)
    expect(screen.queryByText('Eski süzgeç satırı')).toBeNull()
  })

  it('aynı sorgunun sessiz tazelemesi düşerse son veri kalır ve bantta yeniden dene var', async () => {
    render(<SmtpLogView globalAdmin onBack={() => {}} />)
    await screen.findByText('Eski süzgeç satırı')
    const calls = smtpLog.search.mock.calls.length
    smtpLog.search.mockResolvedValueOnce({ success: false, error: 'geçici hata' })
    silentTick()
    await waitFor(() => expect(smtpLog.search.mock.calls.length).toBeGreaterThan(calls))
    await screen.findByText('geçici hata')
    expect(screen.getByText('Eski süzgeç satırı')).toBeInTheDocument()
    expect(document.querySelector('[data-slot="sml-retry"]')).not.toBeNull()
  })

  it('CSV ortak downloadBlob ile iner; tarayıcı başlatmazsa hata toast\'ı, başarı yok', async () => {
    render(<SmtpLogView globalAdmin onBack={() => {}} />)
    await screen.findByText('Eski süzgeç satırı')
    fireEvent.click(screen.getByRole('button', { name: /CSV/ }))
    await screen.findByText(/2 satır dışa aktarıldı|2 rows exported/)
    expect(dl.downloadBlob).toHaveBeenCalledWith(expect.stringMatching(/^smtp-gonderim-logu-.*\.csv$/), expect.any(Blob))
    dl.downloadBlob.mockImplementation(() => false)
    fireEvent.click(screen.getByRole('button', { name: /CSV/ }))
    await screen.findByText(/tarayıcı indirmeyi başlatmadı|browser did not start/i)
    expect(screen.getAllByText(/2 satır dışa aktarıldı|2 rows exported/)).toHaveLength(1)
  })
})

describe('PushLogView — inceleme 2026-12-24', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    dl.downloadBlob.mockImplementation(() => true)
    window.history.replaceState({}, '', '/?tab=health&view=push')
    pushLog.summary.mockResolvedValue({ success: true, data: PUSH_SUMMARY })
    pushLog.search.mockResolvedValue({ success: true, data: PUSH_ROWS, total: 2 })
    pushLog.export.mockResolvedValue({ success: true, data: PUSH_ROWS, count: 2, capped: false })
  })

  it('ilk okuma düşerse "kayıt yok" çizilmez: hata bloğu + yeniden dene', async () => {
    pushLog.search.mockResolvedValueOnce({ success: false, error: 'arama yok' })
    render(<PushLogView globalAdmin onBack={() => {}} />)
    expect(await screen.findByText(/Gönderim günlüğü okunamadı|The delivery log could not be read/i)).toBeInTheDocument()
    expect(screen.queryByText(noRecords)).toBeNull()
    fireEvent.click(screen.getAllByRole('button', { name: /Tekrar dene|Try again/ })[0])
    await screen.findByText('Önceki süzgeç hatası')
  })

  it('süzgeç değişip okuma düşerse önceki süzgecin satırları kalmaz', async () => {
    render(<PushLogView globalAdmin onBack={() => {}} />)
    await screen.findByText('Önceki süzgeç hatası')
    pushLog.summary.mockResolvedValue({ success: false, error: 'özet düştü' })
    fireEvent.click(document.querySelector('[data-slot="stat-item"][data-key="FAILED"]'))
    await waitFor(() => expect(pushLog.search).toHaveBeenLastCalledWith(expect.objectContaining({ status: 'FAILED' })))
    await screen.findByText(/Gönderim günlüğü okunamadı|The delivery log could not be read/i)
    expect(screen.queryByText('Önceki süzgeç hatası')).toBeNull()
  })

  it('aynı sorgunun sessiz tazelemesi düşerse son veri kalır', async () => {
    render(<PushLogView globalAdmin onBack={() => {}} />)
    await screen.findByText('Önceki süzgeç hatası')
    const calls = pushLog.search.mock.calls.length
    pushLog.search.mockResolvedValueOnce({ success: false, error: 'geçici push hatası' })
    silentTick()
    await waitFor(() => expect(pushLog.search.mock.calls.length).toBeGreaterThan(calls))
    await screen.findByText('geçici push hatası')
    expect(screen.getByText('Önceki süzgeç hatası')).toBeInTheDocument()
  })

  it('CSV indirilemezse hata toast\'ı (başarı değil)', async () => {
    dl.downloadBlob.mockImplementation(() => false)
    render(<PushLogView globalAdmin onBack={() => {}} />)
    await screen.findByText('Önceki süzgeç hatası')
    fireEvent.click(screen.getByRole('button', { name: /CSV/ }))
    await screen.findByText(/tarayıcı indirmeyi başlatmadı|browser did not start/i)
    expect(dl.downloadBlob).toHaveBeenCalledWith(expect.stringMatching(/^webhook-push-logu-.*\.csv$/), expect.any(Blob))
    expect(screen.queryByText(/2 satır dışa aktarıldı|2 rows exported/)).toBeNull()
  })
})
