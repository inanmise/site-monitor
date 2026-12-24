import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, waitFor, act, screen, fireEvent, within } from './test-utils.jsx'
import userEvent from '@testing-library/user-event'
import SystemHealth from '../components/admin/SystemHealth.jsx'

// İnceleme 2026-12-24 (Sistem Sağlığı ön yüzü): bayat yanıt, "son kontrol", matris yetkisi, kilit reddi iletisi, okunamayan
// kendi kendini izleme / push özeti / heartbeat ve alt görünüm yükü. Her test, düzeltme kaldırılınca düşecek biçimde kurulur.

const perm = vi.hoisted(() => ({ deny: new Set() }))
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({ canView: () => true, canEdit: () => true, canExecute: (r) => !perm.deny.has(r), perms: {}, loaded: true }),
}))
vi.mock('../hooks/use-mobile.js', () => ({ useIsMobile: () => false }))

const { adminProxy } = vi.hoisted(() => {
  const target = {
    getSystemHealth: vi.fn(), getMetrics: vi.fn(), getHttpMetrics: vi.fn(), getConfigHealth: vi.fn(),
    getHeartbeatTimeline: vi.fn(), getWatchdog: vi.fn(), getUserActivity: vi.fn(),
    forceReleaseLock: vi.fn(), triggerHeartbeat: vi.fn(),
    pushLog: { summary: vi.fn(), search: vi.fn() },
    smtpLog: { summary: vi.fn(), search: vi.fn() },
    dbGrowth: {
      get: vi.fn(() => Promise.resolve({ success: true, data: { supported: false, reason: 'not_postgres', range_days: 90 } })),
      latestAnalysis: vi.fn(() => Promise.resolve({ success: true, data: { analysis: null, running: false } })),
    },
  }
  return {
    adminProxy: new Proxy(target, {
      get(t, prop) {
        if (prop in t || typeof prop === 'symbol') return t[prop]
        t[prop] = vi.fn(() => Promise.resolve({ success: true, data: [] }))
        return t[prop]
      },
    }),
  }
})
vi.mock('../api/client', () => ({
  formatDate: (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: { admin: adminProxy, runScheduler: vi.fn(() => Promise.resolve({ success: true })) },
}))
import { api } from '../api/client'

const HEALTH = {
  scheduler: { running: false, cron: '0 0 * * * *', last_run: '2026-09-27T04:00:00', next_run: '2099-01-01T00:00:00', instance_id: 'pod-a', active_domains: 412 },
  build: { version: '20.86.0', environment: 'prod', uptime_seconds: 3 * 86400 },
  lock: { held: false },
  pool: { active: 3, idle: 7, total: 10, waiting: 0, max_size: 25 },
  executor_pool: { queue_size: 12, queue_capacity: 1000, active_count: 4, pool_size: 20, core_pool_size: 20, max_pool_size: 50, completed_tasks: 84213, caller_runs: 0, saturated: false },
  memory: { used_mb: 812, free_mb: 236, total_mb: 1048, max_mb: 2048, used_pct: 39 },
  scan: { last_run: '2026-09-27T04:00:00', duration_ms: 42150, total: 214, warnings: 3, errors: 1 },
  scan_alarm: false,
  db_ms: 14,
  smtp: { total: 310, attempted: 310, sent: 310, rate: 100, alarm: false, periods: {
    '1d': { total: 48, attempted: 48, sent: 48, rate: 100, alarm: false },
    '7d': { total: 310, attempted: 310, sent: 310, rate: 100, alarm: false },
    '15d': { total: 640, attempted: 640, sent: 640, rate: 100, alarm: false },
    '30d': { total: 1240, attempted: 1240, sent: 1240, rate: 100, alarm: false } } },
  heartbeat: { last_heartbeat: '2026-09-27T04:59:00', minutes_since: 1, alarm: false, recent: ['2026-09-27T04:59:00'] },
  network: { alarm: false, last_error_rate: 0.01, last_network_errors: 1, last_total: 412, threshold: 0.5, min_errors: 3 },
  domain_expiry: { source: 'RDAP', alarm: false, last_success: '2026-09-27T03:00:00' },
  cleanup: { hold_active: false, last_run: '2026-09-27T01:00:00', hours_since: 4, total_deleted: 1, failed_count: 0, never_run: false, alarm: false },
}
const WATCHDOG = { status: 'UP', enabled: true, stale: false, interval_seconds: 60,
  checks: [{ key: 'database', label: 'Veritabanı', status: 'OK', last_result: 'OK', detail: 'x', facts: {} }],
  channels: { email_recipients: 1, push_users: 0, webhook: false, reminder_hours: 6, confirm_checks: 2 } }
const OK_ALL = () => {
  api.admin.getSystemHealth.mockResolvedValue({ success: true, data: HEALTH })
  api.admin.getMetrics.mockResolvedValue({ success: true, data: [] })
  api.admin.getHttpMetrics.mockResolvedValue({ success: true, data: { summary: { total_requests: 10, error_rate_pct: 0, avg_ms: 50, max_ms: 90 }, history: [] } })
  api.admin.getConfigHealth.mockResolvedValue({ success: true, data: { checks: [] } })
  api.admin.getUserActivity.mockResolvedValue({ success: true, data: {} })
  api.admin.getHeartbeatTimeline.mockResolvedValue({ success: true, data: { buckets: [] } })
  api.admin.getWatchdog.mockResolvedValue({ success: true, data: WATCHDOG })
  api.admin.pushLog.summary.mockResolvedValue({ success: true, data: { kpi: { sent: 10, failed: 0, pending: 0, blocked: 0 } } })
}

const overall = () => document.querySelector('[data-slot="health-overall"]')
const toggleOf = (sec) => document.querySelector(`[data-section="${sec}"] [data-slot="stats-toggle"]`)
const reasonsText = () => document.querySelector('[data-slot="health-reasons"]')?.textContent || ''
const refreshBtn = () => within(document.querySelector('[data-slot="health-refresh"]')).getByRole('button', { name: /^(Yenile|Refresh)$/ })
async function renderLoaded(props = {}) {
  const r = render(<SystemHealth systemRole="ADMIN" globalAdmin {...props} />)
  await waitFor(() => expect(overall()).not.toBeNull())
  return r
}

beforeEach(() => {
  vi.clearAllMocks()
  perm.deny = new Set()
  OK_ALL()
  window.history.replaceState(null, '', '/')
})
afterEach(() => {
  vi.useRealTimers()
  window.history.replaceState(null, '', '/')
})

describe('SystemHealth — bayat yanıt ve "son kontrol" (bulgu 1)', () => {
  it('geç gelen ESKİ tur, sonra başlayan turun verisini ezmez', async () => {
    await renderLoaded()
    let releaseStale
    api.admin.getSystemHealth
      .mockImplementationOnce(() => new Promise((r) => { releaseStale = r }))   // tur 2: yavaş + bayat
      .mockResolvedValueOnce({ success: true, data: { ...HEALTH, memory: { ...HEALTH.memory, used_pct: 55 } } })   // tur 3: güncel
    act(() => { document.dispatchEvent(new Event('visibilitychange')) })   // aralık turu (tur 2)
    await waitFor(() => expect(api.admin.getSystemHealth).toHaveBeenCalledTimes(2))
    fireEvent.click(refreshBtn())                                            // elle yenile (tur 3)
    await waitFor(() => expect(document.querySelector('[data-kpi="memory"]').textContent).toMatch(/55/))
    await act(async () => { releaseStale({ success: true, data: { ...HEALTH, memory: { ...HEALTH.memory, used_pct: 97 } } }) })
    await act(async () => { await Promise.resolve() })
    expect(document.querySelector('[data-kpi="memory"]').textContent).toMatch(/55/)
    expect(document.querySelector('[data-kpi="memory"]').textContent).not.toMatch(/97/)
    expect(overall().getAttribute('data-level')).toBe('ok')
  })

  it('her parça düştüyse "son kontrol" zamanı ilerlemez', async () => {
    vi.useFakeTimers({ toFake: ['Date'] })
    vi.setSystemTime(new Date('2026-12-24T09:00:00Z'))
    await renderLoaded()
    const before = document.querySelector('[data-slot="health-checked"]').textContent
    for (const fn of [api.admin.getSystemHealth, api.admin.getMetrics, api.admin.getHttpMetrics, api.admin.getUserActivity, api.admin.getWatchdog]) {
      fn.mockResolvedValue({ success: false, error: 'down' })
    }
    vi.setSystemTime(new Date('2026-12-24T09:07:33Z'))
    fireEvent.click(refreshBtn())
    await screen.findAllByText(/^(Yüklenemedi|Failed to load)$/)
    expect(document.querySelector('[data-slot="health-checked"]').textContent).toBe(before)
  })
})

describe('SystemHealth — global-yalnız eylemler matris yetkisini de ister (bulgu 2)', () => {
  const LOCKED = { ...HEALTH, lock: { held: true, held_by_me: false, locked_by: 'pod-b', locked_until: '2099-01-01T00:00:00' } }
  const open = async (sec) => { const user = userEvent.setup(); await user.click(toggleOf(sec)) }

  it('scheduler.run kapalı → "Şimdi Çalıştır" yok; kilit yetkisi açık → "Kilidi Zorla Aç" var', async () => {
    perm.deny = new Set(['scheduler.run'])
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: LOCKED })
    await renderLoaded()
    await open('sched')
    expect(screen.queryByRole('button', { name: /^(Run Now|Şimdi Çalıştır)$/ })).toBeNull()
    expect(screen.getByRole('button', { name: /^(Force Release Lock|Kilidi Zorla Aç)$/ })).toBeInTheDocument()
  })

  it('system_health.scheduler_lock kapalı → "Kilidi Zorla Aç" yok', async () => {
    perm.deny = new Set(['system_health.scheduler_lock'])
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: LOCKED })
    await renderLoaded()
    await open('sched')
    expect(screen.queryByRole('button', { name: /^(Force Release Lock|Kilidi Zorla Aç)$/ })).toBeNull()
    expect(screen.getByRole('button', { name: /^(Run Now|Şimdi Çalıştır)$/ })).toBeInTheDocument()
  })

  it('system_health.actions kapalı → heartbeat kartında Yenile yok', async () => {
    perm.deny = new Set(['system_health.actions'])
    await renderLoaded()
    await open('heartbeat')
    const hb = document.querySelector('[data-card="heartbeat"]')
    const labels = [...hb.querySelectorAll('button[aria-label]')].map((b) => b.getAttribute('aria-label'))
    expect(labels).not.toContain('Yenile')
    expect(labels).not.toContain('Refresh')
  })

  it('kilit zorla açma reddedilirse sunucunun iletisi gösterilir (genel "hata" değil)', async () => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: LOCKED })
    api.admin.forceReleaseLock.mockResolvedValueOnce({ success: false, error: 'Kilit başka pod tarafından yenilendi; birazdan yeniden deneyin.' })
    await renderLoaded()
    await open('sched')
    fireEvent.click(screen.getByRole('button', { name: /^(Force Release Lock|Kilidi Zorla Aç)$/ }))
    const dlg = await screen.findByRole('dialog')
    fireEvent.click(within(dlg).getByRole('button', { name: /^(Force Release Lock|Kilidi Zorla Aç)$/ }))
    await waitFor(() => expect(api.admin.forceReleaseLock).toHaveBeenCalledTimes(1))
    expect(await screen.findByText('Kilit başka pod tarafından yenilendi; birazdan yeniden deneyin.')).toBeInTheDocument()
  })
})

describe('SystemHealth — okunamayan parçalar görünür (bulgu 3, 5, 6)', () => {
  it('kendi kendini izleme 500 → bölüm GÖRÜNÜR, hata bandı, genel bant ve "yüklenemedi" şeridi söyler', async () => {
    api.admin.getWatchdog.mockResolvedValue({ success: false, status: 500, error: 'sunucu hatası' })
    await renderLoaded()
    expect(document.querySelector('[data-section="watchdog"]')).not.toBeNull()
    expect(reasonsText()).toMatch(/Kendi kendini izleme|Self-monitoring/)
    expect(screen.getAllByRole('alert').map((e) => e.textContent).join(' ')).toMatch(/Kendi kendini izleme|Self-monitoring/)
    const user = userEvent.setup()
    await user.click(toggleOf('watchdog'))
    expect(await screen.findByText(/Kendi kendini izleme durumu yüklenemedi|Couldn't load the self-monitoring status/)).toBeInTheDocument()
  })

  it('okunmuş kendi kendini izleme sonra düşerse eski veri "tazelenemedi" notuyla kalır', async () => {
    await renderLoaded()
    const user = userEvent.setup()
    await user.click(toggleOf('watchdog'))
    api.admin.getWatchdog.mockRejectedValue(new Error('ağ hatası'))
    fireEvent.click(refreshBtn())
    await waitFor(() => expect(document.querySelector('[data-slot="watchdog-stale"]')).not.toBeNull())
    expect(screen.getAllByText(/Veritabanı/).length).toBeGreaterThan(0)
  })

  it('push özeti okunamazsa genel bant "Veri alınamadı: Webhook push özeti" der', async () => {
    api.admin.pushLog.summary.mockResolvedValue({ success: false, error: 'yok' })
    await renderLoaded()
    await waitFor(() => expect(reasonsText()).toMatch(/Webhook push özeti|Webhook push summary/))
    expect(overall().getAttribute('data-level')).not.toBe('ok')
  })

  it('heartbeat okunamadı ({error}) → sinyal "bilinmiyor" (gri), alarm bandı YOK, genel bant okunamadığını söyler', async () => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: { ...HEALTH, heartbeat: { error: 'boom' } } })
    await renderLoaded()
    expect(reasonsText()).toMatch(/Heartbeat sinyali|Heartbeat signal/)
    expect(reasonsText()).not.toMatch(/Sinyal alınamıyor|No signal received/)
    expect(document.querySelector('[data-kpi="uptime"]').textContent).toMatch(/Bilinmiyor|Unknown/)
    const user = userEvent.setup()
    await user.click(toggleOf('heartbeat'))
    expect(document.querySelector('[data-slot="hb-signal"]').getAttribute('data-level')).toBe('unknown')
    expect(screen.queryByText(/^(Sinyal alınamıyor!|No signal received!)$/)).toBeNull()
  })
})

describe('SystemHealth — alt görünüm ana sayfa yükünü durdurur (bulgu 9)', () => {
  it('?view=smtp derin bağlantısı iskeleti beklemez ve 6 uçlu tur atılmaz', async () => {
    window.history.replaceState(null, '', '/?tab=health&view=smtp')
    api.admin.smtpLog.summary.mockResolvedValue({ success: true, data: { kpi: { total: 0 }, timeline: [], teams: [], error_classes: [], top_recipients: [], top_domains: [] } })
    api.admin.smtpLog.search.mockResolvedValue({ success: true, data: [], total: 0 })
    render(<SystemHealth systemRole="ADMIN" globalAdmin />)
    expect(document.querySelector('[data-slot="health-skeleton"]')).toBeNull()
    // Tembel yüklenen SMTP görünümü yük altında 1 sn'yi aşabiliyor (toplu koşuda düştü): bekleme payı geniş
    await waitFor(() => expect(api.admin.smtpLog.search).toHaveBeenCalled(), { timeout: 5000 })
    act(() => { document.dispatchEvent(new Event('visibilitychange')) })
    await act(async () => { await Promise.resolve() })
    expect(api.admin.getSystemHealth).not.toHaveBeenCalled()
    expect(api.admin.pushLog.summary).not.toHaveBeenCalled()
  })
})
