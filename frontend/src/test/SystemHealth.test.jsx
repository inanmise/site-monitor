import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest'
import { render, waitFor, act, screen, fireEvent } from './test-utils.jsx'
import userEvent from '@testing-library/user-event'
import SystemHealth from '../components/admin/SystemHealth.jsx'

// Sürüm & Dağıtım bölümü release_history.read ister — mock: her şey görünür.
vi.mock('../contexts/PermissionsProvider.jsx', () => ({
  usePermissions: () => ({ canView: () => true, canEdit: () => true, canExecute: () => true, perms: {} }),
}))
const mobile = vi.hoisted(() => ({ on: false }))
vi.mock('../hooks/use-mobile.js', () => ({ useIsMobile: () => mobile.on }))

/**
 * Sistem Sağlığı — GERÇEK render testi (2026-09-27 yeniden tasarım: durum konsolu).
 *
 * Neden var: 2026-08-19'da bu ekran üretimde `ReferenceError` ile ErrorBoundary'ye düştü — kullanımlar
 * VARSAYILAN KAPALI akordiyonların içindeydi ve fixture ilgili kapıları açmıyordu. Bu yüzden fixture
 * BACKEND'İN GERÇEK ŞEKLİNİ (SchedulerService + SystemController payload'ı) taşır ve test DOKUZ bölümün
 * hepsini tek tek açar. Fixture'ı budarken dikkat: bir alanı silmek ilgili kapıyı kapatır.
 *
 * Sorgular rol/ad ve `data-slot`/`data-kpi`/`data-section`/`data-level` kancalarıyla — sınıf adıyla DEĞİL.
 */
const { adminProxy } = vi.hoisted(() => {
  const target = {
    getSystemHealth: vi.fn(),
    getMetrics:      vi.fn(),
    getHttpMetrics:  vi.fn(),
    getConfigHealth: vi.fn(),
    getHeartbeatTimeline: vi.fn(),
    getWatchdog: vi.fn(),
    evaluateWatchdog: vi.fn(),
    testWatchdog: vi.fn(),
    pushLog: { summary: vi.fn() },
    // Veritabanı büyümesi (2026-11-13): bölüm açılınca okunur — PostgreSQL olmayan kurulum yanıtı yeter
    dbGrowth: {
      get: vi.fn(() => Promise.resolve({ success: true, data: { supported: false, reason: 'not_postgres', range_days: 90 } })),
      latestAnalysis: vi.fn(() => Promise.resolve({ success: true, data: { analysis: null, running: false } })),
    },
  }
  // Vekil: testin AÇIKÇA kontrol ettiği uçlar elle; geri kalan HER metot ilk erişimde üretilir ve boş başarı döner
  // (bileşen yeni bir uç çağırdığı gün "is not a function" ile CI'da işlenmemiş ret üretmesin).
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
  formatDate:    (s) => s ?? '',
  formatDateSec: (s) => s ?? '',
  api: { admin: adminProxy, runScheduler: vi.fn(() => Promise.resolve({ success: true })) },
}))

import { api } from '../api/client'

/** SchedulerService + SystemController sağlık payload'ının birebir şekli — SAĞLIKLI. */
const HEALTH = {
  scheduler: { running: false, cron: '0 0 * * * *', last_run: '2026-09-27T04:00:00', next_run: '2099-01-01T00:00:00', last_run_id: 'run-1', instance_id: 'pod-a', active_domains: 412 },
  build: { version: '20.86.0', commit: 'a1b2c3d', environment: 'prod', image_version: '20.86.0', helm_revision: 42, started_at: '2026-09-24T01:00:00', uptime_seconds: 3 * 86400 + 4 * 3600 },
  lock: { held: false },
  // ↓ bu üç alan ProgressBar dallarını AÇAR — budarsanız test değersizleşir
  pool: { active: 3, idle: 7, total: 10, waiting: 0, max_size: 25 },
  executor_pool: { queue_size: 12, queue_capacity: 1000, active_count: 4, pool_size: 20, core_pool_size: 20, max_pool_size: 50, completed_tasks: 84213, caller_runs: 0, saturated: false, jvm_start_time: '2026-09-24T01:00:00Z' },
  memory: { used_mb: 812, free_mb: 236, total_mb: 1048, max_mb: 2048, used_pct: 39 },
  scan: { last_run: '2026-09-27T04:00:00', duration_ms: 42150, total: 214, warnings: 3, errors: 1, last_failure: null },
  scan_alarm: false,
  db_ms: 14,
  smtp: { total: 310, attempted: 310, sent: 310, rate: 100, alarm: false, periods: {
    '1d': { total: 48, attempted: 48, sent: 48, rate: 100, alarm: false },
    '7d': { total: 310, attempted: 310, sent: 310, rate: 100, alarm: false },
    '15d': { total: 640, attempted: 640, sent: 640, rate: 100, alarm: false },
    '30d': { total: 1240, attempted: 1240, sent: 1240, rate: 100, alarm: false } } },
  heartbeat: { last_heartbeat: '2026-09-27T04:59:00', minutes_since: 1, alarm: false, recent: ['2026-09-27T04:59:00', '2026-09-27T04:58:00'] },
  network: { alarm: false, last_error_rate: 0.01, last_network_errors: 1, last_total: 412, threshold: 0.5, min_errors: 3, resolved_at: '2026-09-25T10:00:00' },
  domain_expiry: { source: 'RDAP', alarm: false, last_success: '2026-09-27T03:00:00' },
  weekly_availability: { enabled: true, running: false, next_run: '2026-09-28T07:30:00', last_run_at: '2026-09-21T07:30:00', last_run_sent: 7, last_run_teams: 8, last_run_failed: 0, last_run_no_recipient: 1, last_run_year: 2026, last_run_week_no: 38 },
  cleanup: { hold_active: false, last_run: '2026-09-27T01:00:00', hours_since: 4, total_deleted: 18230, failed_count: 0, duration_ms: 42100, never_run: false, alarm: false },
}
const METRICS = Array.from({ length: 12 }, (_, i) => ({ ts: `2026-09-27T0${Math.floor(i / 6)}:${String((i % 6) * 10).padStart(2, '0')}:00`, cpu_process: 20 + i, heap_pct: 40 + i, threads: 80 + i }))
const HTTP = { summary: { total_requests: 184210, error_rate_pct: 0.8, avg_ms: 142, max_ms: 6120 },
  history: Array.from({ length: 12 }, (_, i) => ({ ts: `2026-09-27T04:${String(i * 5).padStart(2, '0')}:00`, count: 500 + i, avg_ms: 100 + i, errors: i % 5 === 0 ? 1 : 0 })) }
const PUSH = { success: true, data: { kpi: { sent: 240, failed: 3, pending: 0, blocked: 0 } } }
const CONFIG = { success: true, data: { overall: 'ok', checks: [{ key: 'smtp', status: 'ok', detail: 'tested_ok:x', tab: 'smtp' }, { key: 'ldap', status: 'ok', detail: 'tested_ok:x', tab: 'ldap' }] } }
const CONFIG_LDAP_WARN = { success: true, data: { overall: 'warn', checks: [{ key: 'smtp', status: 'ok', detail: 'tested_ok:x', tab: 'smtp' }, { key: 'ldap', status: 'warn', detail: 'never_tested', tab: 'ldap' }] } }

/** Kendi kendini izleme yanıtı (WatchdogService.adminStatus şekli) — sağlıklı (2026-10-11). */
const WD_CHECK = (key, label, over = {}) => ({ key, label, problem_text: 'x', default_severity: 'HIGH', status: 'OK', last_result: 'OK',
  severity: null, since: '2026-09-27T03:00:00', evaluated_at: '2026-09-27T04:59:00', detail: label + ' ayrıntı', facts: {}, ...over })
const WATCHDOG = { status: 'UP', enabled: true, stale: false, interval_seconds: 60,
  checks: [WD_CHECK('sweep_leader', 'Tarama liderliği'), WD_CHECK('monitor_sweep', 'İzleme taramaları'), WD_CHECK('cert_sweep', 'Sertifika taraması'),
    WD_CHECK('notifications', 'Bildirim gönderimi'), WD_CHECK('push_outbox', 'Push kuyruğu', { last_result: 'NA', detail: 'Uygulanmaz: kişisel push kapalı.' }),
    WD_CHECK('database', 'Veritabanı')],
  channels: { email_recipients: 2, push_users: 0, webhook: false, reminder_hours: 6, confirm_checks: 2 } }

/** Bölümler — DOM SIRASIYLA (SystemHealth.jsx ORDER). Kendi kendini izleme EN ÜSTTE (2026-10-11), Sürüm & Dağıtım EN SONDA. */
const SECTIONS = ['watchdog', 'sys', 'sched', 'db', 'dbgrowth', 'integrations', 'heartbeat', 'http', 'users', 'releases']

const toggles = () => [...document.querySelectorAll('[data-slot="stats-toggle"]')]
const toggleOf = (sec) => document.querySelector(`[data-section="${sec}"] [data-slot="stats-toggle"]`)
const overall = () => document.querySelector('[data-slot="health-overall"]')

function renderHealth(props = {}) {
  return render(<SystemHealth systemRole="ADMIN" globalAdmin {...props} />)
}
async function renderLoaded(props) {
  const r = renderHealth(props)
  await waitFor(() => expect(overall()).not.toBeNull())
  return r
}

beforeEach(() => {
  vi.clearAllMocks()
  mobile.on = false
  api.admin.getSystemHealth.mockResolvedValue({ success: true, data: HEALTH })
  api.admin.getMetrics.mockResolvedValue({ success: true, data: METRICS })
  api.admin.getHttpMetrics.mockResolvedValue({ success: true, data: HTTP })
  api.admin.getConfigHealth.mockResolvedValue(CONFIG)
  api.admin.getHeartbeatTimeline.mockResolvedValue({ success: true, data: { days: 1, bucket_minutes: 5, buckets: [
    { start: '2026-09-27T04:00:00', expected: 5, received: 5 }, { start: '2026-09-27T04:05:00', expected: 5, received: 0 }, { start: '2026-09-27T04:10:00', expected: 5, received: 3 } ] } })
  api.admin.pushLog.summary.mockResolvedValue(PUSH)
  api.admin.getWatchdog.mockResolvedValue({ success: true, data: WATCHDOG })
  window.history.replaceState(null, '', '/')
})
afterEach(() => { window.history.replaceState(null, '', '/') })

describe('SystemHealth — bölümler hatasız render eder', () => {
  it('yüklenince iskelet, sonra DOKUZ katlanabilir bölüm (sırayla) sunar', async () => {
    renderHealth()
    expect(document.querySelector('[data-slot="health-skeleton"]')).not.toBeNull()
    await waitFor(() => expect(overall()).not.toBeNull())
    expect(document.querySelector('[data-slot="health-skeleton"]')).toBeNull()
    expect([...document.querySelectorAll('[data-section]')].map((el) => el.getAttribute('data-section'))).toEqual(SECTIONS)
    expect(toggles().length).toBe(SECTIONS.length)
  })

  it('2026-09-12: otomatik yenileme notu SON bölümün (Sürüm & Dağıtım) ALTINDA', async () => {
    await renderLoaded()
    const note = document.querySelector('[data-testid="sys-refresh-note"]')
    const lastBar = toggles()[SECTIONS.length - 1]
    expect(lastBar.compareDocumentPosition(note) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy()
  })

  it.each(SECTIONS.map((s, i) => [s, i]))('"%s" bölümü açıldığında çökmez', async (name, index) => {
    const user = userEvent.setup()
    await renderLoaded()
    // Bölüm açılırken bileşen throw ederse ağaç patlar (test-utils'te ErrorBoundary YOK — bilinçli).
    await user.click(toggles()[index])
    expect(toggleOf(name)).toHaveAttribute('aria-expanded', 'true')
    expect(toggles().length).toBe(SECTIONS.length)
  })

  it('Kullanıcı/Oturum olmayan rol için de (USER) bölümler çizilir; yapılandırma sağlığı ucu yalnız global admin için çağrılır', async () => {
    await renderLoaded({ systemRole: 'USER', globalAdmin: false })
    expect(api.admin.getConfigHealth).not.toHaveBeenCalled()
    expect(toggleOf('users')).not.toBeNull()
  })
})

describe('SystemHealth — genel durum bandı', () => {
  it('sağlıklı payload → "ok" bandı, sebep listesi yok', async () => {
    await renderLoaded()
    expect(overall()).toHaveAttribute('data-level', 'ok')
    expect(document.querySelector('[data-slot="health-reasons"]')).toBeNull()
    expect(screen.getByText(/All systems operational|Tüm sistemler çalışıyor/)).toBeInTheDocument()
  })

  it('SMTP alarmı (seçili 7 gün) → "warn" bandı; sebep satırındaki düğme Entegrasyonlar bölümünü açar', async () => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: { ...HEALTH,
      smtp: { ...HEALTH.smtp, periods: { ...HEALTH.smtp.periods, '7d': { total: 310, attempted: 310, sent: 290, rate: 93.5, alarm: true } } } } })
    await renderLoaded()
    expect(overall()).toHaveAttribute('data-level', 'warn')
    const warnGroup = document.querySelector('[data-slot="health-reasons"] [data-severity="warn"]')
    expect(warnGroup).not.toBeNull()
    expect(warnGroup.textContent).toMatch(/SMTP/)
    expect(toggleOf('integrations')).toHaveAttribute('aria-expanded', 'false')
    fireEvent.click(warnGroup.querySelector('[data-slot="reason-go"]'))
    await waitFor(() => expect(toggleOf('integrations')).toHaveAttribute('aria-expanded', 'true'))
  })

  it('heartbeat alarmı → "down" bandı, kritik grubu önce gelir; heap ≥ %85 de kritik', async () => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: { ...HEALTH,
      heartbeat: { ...HEALTH.heartbeat, alarm: true, minutes_since: 12 }, memory: { ...HEALTH.memory, used_pct: 70 } } })
    await renderLoaded()
    expect(overall()).toHaveAttribute('data-level', 'down')
    const groups = [...document.querySelectorAll('[data-slot="health-reasons"] [data-severity]')].map((g) => g.getAttribute('data-severity'))
    expect(groups).toEqual(['down', 'warn'])
    expect(document.querySelector('[data-severity="down"]').textContent).toMatch(/No signal received|Sinyal alınamıyor/)
  })

  it('Duraklat → çip "paused", not değişir, otomatik aralık kapanır; Sürdür → yeniden ister; Yenile düğmesi anında ister', async () => {
    await renderLoaded()
    const calls = api.admin.getSystemHealth.mock.calls.length
    fireEvent.click(screen.getAllByRole('button', { name: /^Pause$|^Duraklat$/ })[0])
    expect(document.querySelector('[data-slot="health-checked"]')).toHaveAttribute('data-paused', 'true')
    expect(document.querySelector('[data-testid="sys-refresh-note"]').textContent).toMatch(/paused|duraklatıldı/)
    fireEvent.click(screen.getAllByRole('button', { name: /^Resume$|^Sürdür$/ })[0])
    await waitFor(() => expect(api.admin.getSystemHealth.mock.calls.length).toBeGreaterThan(calls))
    expect(document.querySelector('[data-slot="health-checked"]')).toHaveAttribute('data-paused', 'false')
    const before = api.admin.getSystemHealth.mock.calls.length
    fireEvent.click(screen.getAllByRole('button', { name: /^Refresh$|^Yenile$/ })[0])
    await waitFor(() => expect(api.admin.getSystemHealth.mock.calls.length).toBe(before + 1))
  })
})

describe('SystemHealth — KPI ızgarası', () => {
  it('sekiz KPI; tonlar modelden (bellek %70 → warn, SMTP bozuk → entegrasyon warn); seri olanlarda kıvılcım', async () => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: { ...HEALTH, memory: { ...HEALTH.memory, used_pct: 70 },
      smtp: { ...HEALTH.smtp, periods: { ...HEALTH.smtp.periods, '7d': { total: 10, attempted: 10, sent: 9, rate: 90, alarm: true } } } } })
    await renderLoaded()
    const grid = document.querySelector('[data-slot="health-kpis"]')
    expect([...grid.querySelectorAll('[data-kpi]')].map((el) => el.getAttribute('data-kpi')))
      .toEqual(['uptime', 'scheduler', 'executor', 'db', 'http-ms', 'http-err', 'memory', 'integrations'])
    expect(grid.querySelector('[data-kpi="memory"]')).toHaveAttribute('data-tone', 'warn')
    expect(grid.querySelector('[data-kpi="integrations"]')).toHaveAttribute('data-tone', 'warn')
    expect(grid.querySelector('[data-kpi="uptime"]')).toHaveAttribute('data-tone', 'ok')
    expect(grid.querySelector('[data-kpi="uptime"]').textContent).toMatch(/3 d 4 hr|3 g 4 sa/)
    expect(grid.querySelector('[data-kpi="http-ms"] [data-slot="health-spark"]')).not.toBeNull()
    expect(grid.querySelector('[data-kpi="memory"] [data-slot="health-spark"]')).not.toBeNull()
    expect(grid.querySelector('[data-kpi="executor"] [data-slot="health-spark"]')).toBeNull()
  })

  it('KPI tıklaması ilgili bölümü açar (yürütücü → Zamanlayıcı ve yürütücüler; HTTP süre → HTTP)', async () => {
    await renderLoaded()
    fireEvent.click(document.querySelector('[data-kpi="executor"]'))
    await waitFor(() => expect(toggleOf('sched')).toHaveAttribute('aria-expanded', 'true'))
    expect(document.querySelectorAll('[data-section="sched"] [role="progressbar"]').length, 'kuyruk + thread + havuz = 3 çubuk').toBeGreaterThanOrEqual(3)
    fireEvent.click(document.querySelector('[data-kpi="http-ms"]'))
    await waitFor(() => expect(toggleOf('http')).toHaveAttribute('aria-expanded', 'true'))
    expect(toggleOf('sched')).toHaveAttribute('aria-expanded', 'false')   // tek açık bölüm
    expect(document.querySelector('[data-slot="http-charts"]')).not.toBeNull()
  })

  // 2026-10-09: alttaki bölüm açılınca üstteki kapanır ve dokunulan başlık yukarı kayıp gözden kaçıyordu.
  it('bölüm başlığına dokununca AÇILAN bölüm görünüme kaydırılır (block:start); kapatınca kaydırma yok; azaltılmış harekette animasyonsuz', async () => {
    const calls = []
    const origScroll = HTMLElement.prototype.scrollIntoView
    const origMatch = window.matchMedia
    HTMLElement.prototype.scrollIntoView = function scrollIntoView(opts) { calls.push([this, opts]) }
    try {
      await renderLoaded()
      calls.length = 0
      fireEvent.click(toggleOf('http'))
      await waitFor(() => expect(toggleOf('http')).toHaveAttribute('aria-expanded', 'true'))
      await waitFor(() => expect(calls.length).toBe(1))
      expect(calls[0][0]).toBe(document.querySelector('[data-section="http"]'))
      expect(calls[0][1]).toEqual({ behavior: 'smooth', block: 'start' })

      calls.length = 0
      fireEvent.click(toggleOf('http'))                                  // kapat
      await waitFor(() => expect(toggleOf('http')).toHaveAttribute('aria-expanded', 'false'))
      await act(() => new Promise((r) => setTimeout(r, 80)))
      expect(calls).toHaveLength(0)

      window.matchMedia = (q) => ({ ...origMatch(q), matches: q === '(prefers-reduced-motion: reduce)' })
      fireEvent.click(toggleOf('sched'))
      await waitFor(() => expect(calls.length).toBe(1))
      expect(calls[0][0]).toBe(document.querySelector('[data-section="sched"]'))
      expect(calls[0][1]).toEqual({ behavior: 'auto', block: 'start' })
    } finally {
      HTMLElement.prototype.scrollIntoView = origScroll
      window.matchMedia = origMatch
    }
  })
})

describe('SystemHealth — derin bağlantı ve aynı sekme param olayı', () => {
  it("'sm:tab-params' {sec:'releases'} son bölümü açar", async () => {
    await renderLoaded()
    expect(document.querySelector('[data-slot="deploy-panel"]')).toBeNull()
    await act(async () => { window.dispatchEvent(new CustomEvent('sm:tab-params', { detail: { sec: 'releases' } })) })
    await waitFor(() => expect(toggleOf('releases')).toHaveAttribute('aria-expanded', 'true'))
  })

  it('?sec=integrations derin bağlantısı bölümü açık getirir; bilinmeyen değer yok sayılır', async () => {
    window.history.replaceState(null, '', '/?tab=health&sec=integrations')
    await renderLoaded()
    expect(toggleOf('integrations')).toHaveAttribute('aria-expanded', 'true')
    expect(document.querySelector('[data-slot="integrations-grid"]')).not.toBeNull()
  })
})

describe('SystemHealth — Entegrasyonlar', () => {
  it('Alan Adı Süre Kaynağı DEGRADED: turuncu uyarı + ardışık sayı, kesinti bandı YOK (2026-11-19)', async () => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: { ...HEALTH,
      domain_expiry: { source: 'DEGRADED', alarm: false, consecutive_failures: 1, outage_after: 3, last_success: '2026-09-27T03:00:00',
        reason: 'connect timed out', scope: 'cluster' } } })
    window.history.replaceState(null, '', '/?sec=integrations')
    await renderLoaded()
    const card = document.querySelector('[data-integration="domain"]').closest('[data-slot="sys-card"]')
    expect(document.querySelector('[data-integration="domain"]').getAttribute('data-level')).toBe('warn')
    const warn = card.querySelector('[data-slot="dom-degraded"]')
    expect(warn).not.toBeNull()
    expect(warn.textContent).toMatch(/\(1 in a row\)|\(art arda 1\)/)
    expect(card.textContent).toMatch(/Last lookup failed|Son sorgu başarısız/)
    expect(card.textContent).not.toMatch(/RDAP lookups failing|RDAP sorguları başarısız/)
  })

  it('her karta seviye rozeti; push oranı YÜZDE (98.8%) — eski 0.98…% hatası yok; LDAP kartı yapılandırma sağlığından', async () => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: { ...HEALTH,
      smtp: { ...HEALTH.smtp, periods: { ...HEALTH.smtp.periods, '7d': { total: 310, attempted: 310, sent: 290, rate: 93.5, alarm: true } } },
      domain_expiry: { source: 'FALLBACK', alarm: false, last_success: '2026-09-27T03:00:00', reason: 'RDAP bootstrap timeout' } } })
    api.admin.getConfigHealth.mockResolvedValue(CONFIG_LDAP_WARN)
    window.history.replaceState(null, '', '/?sec=integrations')
    await renderLoaded()
    // LDAP uyarısı da genel banda düşer (okunabilir metinle, ham kodla değil)
    expect(document.querySelector('[data-slot="health-reasons"]').textContent).toMatch(/LDAP: never tested|LDAP: hiç test edilmedi/)
    const lv = (k) => document.querySelector(`[data-integration="${k}"]`)?.getAttribute('data-level')
    expect(lv('smtp')).toBe('warn')
    expect(lv('push')).toBe('ok')
    expect(lv('weekly')).toBe('ok')
    expect(lv('domain')).toBe('warn')
    expect(lv('network')).toBe('ok')
    expect(lv('ldap')).toBe('warn')
    expect(lv('cleanup')).toBe('ok')
    const push = document.querySelector('[data-testid="push-card"]')
    expect(push.textContent).toContain('98.8%')
    expect(push.textContent).not.toMatch(/0\.98/)
    expect(document.querySelector('[data-integration="ldap"]').closest('[data-slot="sys-card"]').textContent).toMatch(/never tested|hiç test edilmedi/)
    // Global admin → "Şimdi test et" düğmeleri (SMTP + LDAP)
    expect(screen.getAllByRole('button', { name: /^Test now$|^Şimdi test et$/ }).length).toBe(2)
  })

  it('global admin değilse LDAP kartı ve test düğmeleri yok; "Şimdi test et" SMTP testini çağırır', async () => {
    window.history.replaceState(null, '', '/?sec=integrations')
    await renderLoaded({ globalAdmin: false })
    expect(document.querySelector('[data-integration="ldap"]')).toBeNull()
    expect(screen.queryByRole('button', { name: /^Test now$|^Şimdi test et$/ })).toBeNull()
  })

  it('"Şimdi test et" → testSmtp / testLdap uçları', async () => {
    api.admin.testSmtp = vi.fn(() => Promise.resolve({ success: true, message: 'ok' }))
    api.admin.testLdap = vi.fn(() => Promise.resolve({ success: false, error: 'bind failed' }))
    window.history.replaceState(null, '', '/?sec=integrations')
    await renderLoaded()
    const btns = screen.getAllByRole('button', { name: /^Test now$|^Şimdi test et$/ })
    fireEvent.click(btns[0])
    await waitFor(() => expect(api.admin.testSmtp).toHaveBeenCalledTimes(1))
    fireEvent.click(btns[1])
    await waitFor(() => expect(api.admin.testLdap).toHaveBeenCalledTimes(1))
  })
})

// 2026-09-10: Görev Kuyruğu kartı doygunluğu görünür kılar (kapasite 5000, thread 20/50)
describe('SystemHealth — Zamanlayıcı ve yürütücüler uyarıları', () => {
  async function openSched(health) {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: health })
    window.history.replaceState(null, '', '/?sec=sched')
    await renderLoaded()
  }

  it('sağlıklı havuzda doygunluk uyarısı YOK, caller-runs satırı 0, ipucu tetiği max thread sayısını taşır', async () => {
    await openSched({ ...HEALTH, executor_pool: { ...HEALTH.executor_pool, queue_capacity: 5000, max_pool_size: 50, caller_runs: 0, saturated: false } })
    expect(document.querySelector('[data-testid="queue-saturated"]')).toBeNull()
    expect(document.querySelector('[data-testid="queue-caller-runs"]')).toBeNull()
    expect(document.querySelector('[data-section="sched"] [data-slot="section-level"]')).toHaveAttribute('data-level', 'ok')
    expect([...document.querySelectorAll('dt')].some((d) => /caller-runs/i.test(d.textContent))).toBe(true)
  })

  it('kuyruk %80 üstünde ya da saturated=true iken uyarı bandı, kırmızı sayaç ve TAM çerçeve (sol şerit YOK)', async () => {
    await openSched({ ...HEALTH, executor_pool: { ...HEALTH.executor_pool, queue_size: 4500, queue_capacity: 5000, caller_runs: 12, saturated: true } })
    await waitFor(() => expect(document.querySelector('[data-testid="queue-saturated"]')).not.toBeNull())
    const alarmCard = document.querySelector('[data-slot="sys-card"][data-card="executor"][data-alarm="true"]')
    expect(alarmCard).not.toBeNull()
    expect(alarmCard.className).not.toMatch(/border-l-|before:|shadow-\[inset/)
    expect(document.querySelector('[data-hot="true"]')?.textContent).toBe('12')
    expect(document.querySelector('[data-section="sched"] [data-slot="section-level"]')).toHaveAttribute('data-level', 'warn')
    expect(overall()).toHaveAttribute('data-level', 'warn')
  })

  it('yalnız caller-runs > 0 (kuyruk boş) → ayrı uyarı bandı', async () => {
    await openSched({ ...HEALTH, executor_pool: { ...HEALTH.executor_pool, queue_size: 0, caller_runs: 3, saturated: false } })
    expect(document.querySelector('[data-testid="queue-caller-runs"]')).not.toBeNull()
    expect(document.querySelector('[data-testid="queue-saturated"]')).toBeNull()
  })

  it('"Şimdi Çalıştır" zamanlayıcıyı tetikler ve bilgi bandı çıkar', async () => {
    await openSched(HEALTH)
    fireEvent.click(screen.getByRole('button', { name: /Run Now|Şimdi Çalıştır/ }))
    await waitFor(() => expect(api.runScheduler).toHaveBeenCalledTimes(1))
    await screen.findByText(/Check triggered|Kontrol başlatıldı/)
  })

  it('tarama hızlı yoklaması üst üste istek biriktirmez: yanıt gelmeden sonraki istek atılmaz (2026-10-09)', async () => {
    await openSched(HEALTH)
    const before = api.admin.getSystemHealth.mock.calls.length
    let release = null
    api.admin.getSystemHealth.mockImplementation(() => new Promise((r) => { release = r }))
    vi.useFakeTimers()
    try {
      fireEvent.click(screen.getByRole('button', { name: /Run Now|Şimdi Çalıştır/ }))
      await act(async () => { await vi.advanceTimersByTimeAsync(2100) })
      expect(api.admin.getSystemHealth.mock.calls.length - before).toBe(1)
      await act(async () => { await vi.advanceTimersByTimeAsync(20_000) })
      expect(api.admin.getSystemHealth.mock.calls.length - before).toBe(1)   // eskisi (setInterval): ~11 eşzamanlı istek
      await act(async () => {
        release({ success: true, data: { ...HEALTH, scheduler: { ...HEALTH.scheduler, running: true } } })
        await vi.advanceTimersByTimeAsync(2100)
      })
      expect(api.admin.getSystemHealth.mock.calls.length - before).toBe(2)   // yanıt geldi → 2 sn sonra sıradaki
    } finally {
      vi.useRealTimers()
    }
  })
})

describe('SystemHealth — bölüm hataları ve telefon düzeni', () => {
  it('metrik ucu düşerse Uygulama bölümünde hata bloğu + "Tekrar dene" yeniden ister; genel bant da listeler', async () => {
    api.admin.getMetrics.mockRejectedValueOnce(new Error('metrics down')).mockResolvedValue({ success: true, data: METRICS })
    window.history.replaceState(null, '', '/?sec=sys')
    await renderLoaded()
    const block = await waitFor(() => { const el = document.querySelector('[data-section="sys"] [data-slot="empty"][data-tone="danger"]'); expect(el).not.toBeNull(); return el })
    expect(overall()).toHaveAttribute('data-level', 'warn')
    expect(document.querySelector('[data-slot="alert"][data-tone="danger"]').textContent).toMatch(/Failed to load|Yüklenemedi/)
    fireEvent.click([...block.querySelectorAll('button')].find((b) => /Try again|Tekrar dene/.test(b.textContent)))
    await waitFor(() => expect(document.querySelector('[data-section="sys"] [data-slot="jvm-charts"]')).not.toBeNull())
    expect(api.admin.getMetrics).toHaveBeenCalledTimes(2)
  })

  it('heartbeat bölümü: 24 saatlik şerit ucundan çizilir; uç düşerse "Tekrar dene"', async () => {
    api.admin.getHeartbeatTimeline.mockRejectedValueOnce(new Error('tl down'))
    window.history.replaceState(null, '', '/?sec=heartbeat')
    await renderLoaded()
    const block = await waitFor(() => { const el = document.querySelector('[data-section="heartbeat"] [data-slot="empty"][data-tone="danger"]'); expect(el).not.toBeNull(); return el })
    fireEvent.click([...block.querySelectorAll('button')].find((b) => /Try again|Tekrar dene/.test(b.textContent)))
    await waitFor(() => expect(document.querySelector('[data-testid="hb-strip"]')).not.toBeNull())
    expect(api.admin.getHeartbeatTimeline).toHaveBeenCalledTimes(2)
  })

  it('telefonda (useIsMobile) yapışkan mini durum şeridi çizilir; masaüstünde yok', async () => {
    mobile.on = true
    await renderLoaded()
    const bar = document.querySelector('[data-slot="health-sticky"]')
    expect(bar).not.toBeNull()
    expect(bar).toHaveAttribute('data-level', 'ok')
    mobile.on = false
  })

  it('masaüstünde yapışkan şerit yok', async () => {
    await renderLoaded()
    expect(document.querySelector('[data-slot="health-sticky"]')).toBeNull()
  })
})

// 2026-09-26: Veritabanı Analitiği yeniden tasarımı — yükleme hatası yutulmaz, bant + "Tekrar dene"
describe('SystemHealth — Veritabanı Analitiği yükleme hatası', () => {
  it('uç reddedilirse hata bandı çıkar; "Tekrar dene" yeniden ister ve veri gelince KPI kartları çizilir', async () => {
    api.admin.getDbAnalytics = vi.fn()
      .mockRejectedValueOnce(new Error('db down'))
      .mockResolvedValue({ success: true, data: { summary: { queries: 5, db_size: '10 MB', pgss: true }, connections: { active: 2, max: 50 } } })
    const user = userEvent.setup()
    await renderLoaded()
    await user.click(toggleOf('db'))
    const alert = await waitFor(() => {
      const el = document.querySelector('[data-testid="db-analytics"] [role="alert"]')
      expect(el).not.toBeNull()
      return el
    }, { timeout: 5000 })   // panel tembel parça (2026-11-06, PF4 O3) — soğuk dönüştürmede ilk yükleme 1 sn'yi aşabilir
    expect(alert.textContent).toContain('db down')
    await user.click([...alert.querySelectorAll('button')].find((b) => /Tekrar dene|Try again/.test(b.textContent)))
    await waitFor(() => expect(document.querySelector('[data-kpi="connections"]')?.textContent).toContain('2 / 50'))
    expect(api.admin.getDbAnalytics).toHaveBeenCalledTimes(2)
    expect(document.querySelector('[data-testid="db-analytics"] [role="alert"]')).toBeNull()
  })
})

describe('SystemHealth — haftalık erişilebilirlik günlükleri', () => {
  it('Entegrasyonlar → haftalık kart CTA → pencere; satırlar Table, boşsa StatusBlock', async () => {
    api.admin.getWeeklyAvailHistory = vi.fn(() => Promise.resolve({ success: true, data: [
      { id: 1, sent_at: '2026-09-21T07:30:00', team: 'Takım A', to: 'takim-a@example.com', status: 'SENT', trigger: 'WEEKLY_AVAILABILITY' },
      { id: 2, sent_at: '2026-09-21T07:31:00', team: 'Takım B', to: 'takim-b@example.com', status: 'FAILED: relay', trigger: 'WEEKLY_AVAILABILITY_TEST' } ] }))
    api.admin.getWeeklyAvailHistoryItem = vi.fn(() => Promise.resolve({ success: true, data: { id: 1, team: 'Takım A', to: 'takim-a@example.com', subject: 'Haftalık', sent_at: '2026-09-21T07:30:00', status: 'SENT', html: '<p>x</p>' } }))
    window.history.replaceState(null, '', '/?sec=integrations')
    await renderLoaded()
    fireEvent.click(screen.getByRole('button', { name: /Click to view delivery logs|Gönderim loglarını görmek/ }))
    const table = await waitFor(() => { const el = document.querySelector('[data-testid="wa-logs"]'); expect(el).not.toBeNull(); return el },
      { timeout: 5000 })   // pencere tembel parça (2026-11-06, PF4 O3)
    // 2026-10-01 yeniden tasarım: gün başlığı satırları da tbody'de — veri satırları `data-slot="wa-row"`
    expect(table.querySelectorAll('[data-slot="wa-row"]').length).toBe(2)
    fireEvent.click(table.querySelector('[data-slot="wa-row"]'))
    await waitFor(() => expect(api.admin.getWeeklyAvailHistoryItem).toHaveBeenCalledWith(1))
    await waitFor(() => expect(document.querySelectorAll('[role="dialog"]').length).toBe(2))
  })
})

describe('SystemHealth — kendi kendini izleme (2026-10-11)', () => {
  it('bölüm açılınca kontroller durumlarıyla; kanal özeti; dış izleyici adresi', async () => {
    const user = userEvent.setup()
    await renderLoaded()
    await user.click(toggleOf('watchdog'))
    const sec = await waitFor(() => {
      const el = document.querySelector('[data-slot="watchdog-section"]')
      expect(el).not.toBeNull()
      return el
    })
    expect(sec).toHaveAttribute('data-status', 'UP')
    const rows = [...sec.querySelectorAll('[data-slot="watchdog-check"]')]
    expect(rows.map((r) => r.getAttribute('data-key'))).toEqual(['sweep_leader', 'monitor_sweep', 'cert_sweep', 'notifications', 'push_outbox', 'database'])
    expect(sec.querySelector('[data-key="push_outbox"]')).toHaveAttribute('data-state', 'na')
    expect(sec.querySelector('[data-slot="watchdog-channels"]')).toHaveTextContent(/2 (e-mail recipients|e-posta alıcısı)/)
    expect(sec.querySelector('[data-slot="watchdog-public-url"]')).toHaveTextContent('/api/public/health/watchdog')
  })

  it('onaylı kritik sorun genel bandı kritiğe çeker ve sebep olarak listelenir; şimdi değerlendir + test uçları', async () => {
    const user = userEvent.setup()
    api.admin.getWatchdog.mockResolvedValue({ success: true, data: { ...WATCHDOG, status: 'DOWN', checks: WATCHDOG.checks.map((c) => (c.key === 'sweep_leader'
      ? { ...c, status: 'PROBLEM', last_result: 'PROBLEM', severity: 'CRITICAL', notified_at: '2026-09-27T04:58:00', notified_kind: 'ALERT' } : c)) } })
    api.admin.evaluateWatchdog.mockResolvedValue({ success: true, data: { ...WATCHDOG, round: { alerts: 0, recoveries: 1 } } })
    api.admin.testWatchdog.mockResolvedValue({ success: true, data: { outcome: 'DELIVERED' } })
    await renderLoaded()
    expect(overall()).toHaveAttribute('data-level', 'down')
    expect(document.querySelector('[data-slot="health-reasons"]')).toHaveTextContent(/Tarama liderliği/)
    await user.click(toggleOf('watchdog'))
    const row = await waitFor(() => {
      const el = document.querySelector('[data-slot="watchdog-check"][data-key="sweep_leader"]')
      expect(el).not.toBeNull()
      return el
    })
    expect(row).toHaveAttribute('data-state', 'problem')
    await user.click(screen.getByRole('button', { name: /Evaluate now|Şimdi değerlendir/ }))
    await waitFor(() => expect(api.admin.evaluateWatchdog).toHaveBeenCalledTimes(1))
    await waitFor(() => expect(document.querySelector('[data-slot="watchdog-section"]')).toHaveAttribute('data-status', 'UP'))
    await user.click(screen.getByRole('button', { name: /Send test notification|Test bildirimi gönder/ }))
    await waitFor(() => expect(api.admin.testWatchdog).toHaveBeenCalledTimes(1))
  })

  // İnceleme 2026-12-24: yalnız uç YOK (404 / 405, eski sürüm) ya da YETKİSİZ (403) iken bölüm çizilmez. Başka her okuma hatası
  // (5xx, ağ) bölümü hata bandıyla gösterir — eskiden bölüm sessizce kayboluyordu (bkz. SystemHealthReviewFix.test.jsx).
  it('uç yetkisizse (403) ya da yoksa (404) bölüm çizilmez', async () => {
    api.admin.getWatchdog.mockResolvedValue({ success: false, status: 403, error: 'forbidden' })
    const { unmount } = await renderLoaded()
    expect(toggleOf('watchdog')).toBeNull()
    expect(toggleOf('sys')).not.toBeNull()
    unmount()
    api.admin.getWatchdog.mockResolvedValue({ success: false, status: 404, error: 'not found' })
    await renderLoaded()
    expect(toggleOf('watchdog')).toBeNull()
  })

  it('test düğmesi yalnız global yöneticide', async () => {
    const user = userEvent.setup()
    await renderLoaded({ globalAdmin: false })
    await user.click(toggleOf('watchdog'))
    await waitFor(() => expect(document.querySelector('[data-slot="watchdog-section"]')).not.toBeNull())
    expect(screen.queryByRole('button', { name: /Send test notification|Test bildirimi gönder/ })).toBeNull()
    expect(screen.getByRole('button', { name: /Evaluate now|Şimdi değerlendir/ })).toBeInTheDocument()
  })
})

// ── 20.165.1 bugfix (PKG-8a) — Theme G / UIA-D1..D5 ─────────────────────────────────────────────────────────────────────
describe('SystemHealth — kapsamlı müdür (ADMIN, global değil): sunucunun reddettiği eylemler YOK (UIA-D1 / D2)', () => {
  const open = async (sec) => { const user = userEvent.setup(); await user.click(toggleOf(sec)) }

  it('Zamanlayıcı: "Şimdi çalıştır" ve kilidi zorla aç YOK; heartbeat yenile YOK', async () => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: { ...HEALTH, lock: { held: true, held_by_me: false, locked_by: 'pod-b', locked_until: '2099-01-01T00:00:00' } } })
    await renderLoaded({ systemRole: 'ADMIN', globalAdmin: false })
    await open('sched')
    expect(screen.queryByRole('button', { name: /^(Run Now|Şimdi Çalıştır)$/ })).toBeNull()
    expect(screen.queryByRole('button', { name: /^(Force Release Lock|Kilidi Zorla Aç)$/ })).toBeNull()
    await open('heartbeat')
    const hb = document.querySelector('[data-card="heartbeat"]')
    expect([...hb.querySelectorAll('button[aria-label]')].map((b) => b.getAttribute('aria-label'))).not.toContain('Refresh')
    expect([...hb.querySelectorAll('button[aria-label]')].map((b) => b.getAttribute('aria-label'))).not.toContain('Yenile')
  })

  it('Entegrasyonlar: haftalık erişilebilirlik kartında gönderim logu CTA YOK, kart tıklanmaz (uç global-yalnız)', async () => {
    await renderLoaded({ systemRole: 'ADMIN', globalAdmin: false })
    await open('integrations')
    expect(screen.queryByRole('button', { name: /Click to view delivery logs|Gönderim loglarını görmek için tıklayın/ })).toBeNull()
  })

  it('Sürüm & Dağıtım: kapsamlı müdür matris yetkisi olsa da elle kayıt / geri doldurma YOK (requireNotScopedAdmin)', async () => {
    await renderLoaded({ systemRole: 'ADMIN', globalAdmin: false })
    await open('releases')
    await waitFor(() => expect(document.querySelector('[data-slot="deploy-actions"]')).not.toBeNull(), { timeout: 5000 })
    expect(screen.queryByRole('button', { name: /Elle kayıt ekle|Add manual record/ })).toBeNull()
    expect(screen.queryByRole('button', { name: /Denetimden geri doldur|Backfill from audit/ })).toBeNull()
  })

  it('global yönetici: aynı eylemler görünür', async () => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: { ...HEALTH, lock: { held: true, held_by_me: false, locked_by: 'pod-b', locked_until: '2099-01-01T00:00:00' } } })
    await renderLoaded()
    await open('sched')
    expect(screen.getByRole('button', { name: /^(Run Now|Şimdi Çalıştır)$/ })).toBeInTheDocument()
    expect(screen.getByRole('button', { name: /^(Force Release Lock|Kilidi Zorla Aç)$/ })).toBeInTheDocument()
    await open('integrations')
    expect(screen.getByRole('button', { name: /Click to view delivery logs|Gönderim loglarını görmek için tıklayın/ })).toBeInTheDocument()
    await open('releases')
    await waitFor(() => expect(document.querySelector('[data-slot="deploy-actions"]')).not.toBeNull(), { timeout: 5000 })
    expect(screen.getByRole('button', { name: /Elle kayıt ekle|Add manual record/ })).toBeInTheDocument()
  })
})

describe('SystemHealth — "Şimdi çalıştır" reddi (UIA-D3)', () => {
  it('sunucu success:false → hata iletisi, "tetiklendi" YOK, 2 sn yoklama BAŞLAMAZ', async () => {
    await renderLoaded()
    api.runScheduler.mockResolvedValueOnce({ success: false, error: 'Bu işlem yalnız global yöneticiye açık.' })
    const user = userEvent.setup()
    await user.click(toggleOf('sched'))
    const calls = api.admin.getSystemHealth.mock.calls.length
    vi.useFakeTimers()
    try {
      await act(async () => { fireEvent.click(screen.getByRole('button', { name: /^(Run Now|Şimdi Çalıştır)$/ })) })
      await act(async () => { await Promise.resolve() })
      expect(screen.getByText('Bu işlem yalnız global yöneticiye açık.')).toBeInTheDocument()
      expect(screen.queryByText(/^(Check triggered\.|Kontrol başlatıldı\.)$/)).toBeNull()
      await act(async () => { vi.advanceTimersByTime(6500) })
      expect(api.admin.getSystemHealth.mock.calls.length).toBe(calls)   // yoklama yok
    } finally { vi.useRealTimers() }
  })
})

describe('SystemHealth — okunamayan alt yük yeşil çizilmez (UIA-D5)', () => {
  it('kilit okunamadı ({held:false, error}) → "Serbest" değil "Bilinmiyor"', async () => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: { ...HEALTH, lock: { held: false, error: 'db down' } } })
    await renderLoaded()
    const user = userEvent.setup()
    await user.click(toggleOf('sched'))
    const card = document.querySelector('[data-card="lock"]')
    expect(card.querySelector('[data-kind="unknown"]')).not.toBeNull()
    expect(card.querySelector('[data-kind="free"]')).toBeNull()
    expect(card.querySelector('[data-slot="lock-unavailable"]')).not.toBeNull()
  })

  it('SMTP özeti okunamadı ({error}, periods yok) → seviye "unknown", %100 yazılmaz', async () => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: { ...HEALTH, smtp: { total: 0, attempted: 0, sent: 0, rate: 100, alarm: false, error: 'boom' } } })
    await renderLoaded()
    const user = userEvent.setup()
    await user.click(toggleOf('integrations'))
    expect(document.querySelector('[data-integration="smtp"]')).toHaveAttribute('data-level', 'unknown')
    expect(document.querySelector('[data-slot="smtp-unavailable"]')).not.toBeNull()
  })

  it('FE-8: kilit okunamadıysa genel bant "Tüm sistemler çalışıyor" DEMEZ — sebep "Veri alınamadı: Zamanlayıcı kilidi"', async () => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: { ...HEALTH, lock: { held: false, error: 'db down' } } })
    await renderLoaded()
    const band = document.querySelector('[data-slot="health-overall"]')
    expect(band).not.toHaveAttribute('data-level', 'ok')
    expect(band.textContent).toMatch(/(Data unavailable: Scheduler lock|Veri alınamadı: Zamanlayıcı kilidi)/)
  })
})

describe('SystemHealth — bekçi test bildirimi başarısız (UIA-D9)', () => {
  it('toast hangi kanalın ne olduğunu arayüz dilinde söyler; ham Türkçe sunucu durumu basılmaz', async () => {
    api.admin.testWatchdog.mockResolvedValue({ success: true, data: { outcome: 'FAILED', email: 'SKIPPED: alıcı yok', webhook: 'FAILED: yanıt yok', push: null } })
    const user = userEvent.setup()
    await renderLoaded()
    await user.click(toggleOf('watchdog'))
    await user.click(await screen.findByRole('button', { name: /Send test notification|Test bildirimi gönder/ }))
    const msg = await screen.findByText(/(e-mail|e-posta): (Skipped|Atlandı) · webhook: (Not delivered|Gönderilemedi) · push: —/)
    expect(msg.textContent).not.toContain('alıcı yok')
    expect(msg.textContent).not.toContain('yanıt yok')
  })

  it('İ3 inceleme #10: webhook 202 ACCEPTED "gönderildi" ya da "Gönderilemedi" değil — teslim doğrulanamadı, çevrilmiş', async () => {
    api.admin.testWatchdog.mockResolvedValue({ success: true, data: { outcome: 'DELIVERED', email: 'SKIPPED', webhook: 'ACCEPTED: 202 — kanal teslimi doğrulanamadı', push: 'SKIPPED' } })
    const user = userEvent.setup()
    await renderLoaded()
    await user.click(toggleOf('watchdog'))
    await user.click(await screen.findByRole('button', { name: /Send test notification|Test bildirimi gönder/ }))
    const msg = await screen.findByText(/webhook: (Accepted — delivery to the channel not confirmed|Kabul edildi — kanala teslim doğrulanamadı)/)
    expect(msg.textContent).not.toContain('kanal teslimi')
    expect(msg.textContent).not.toMatch(/Not delivered|Gönderilemedi/)
  })
})


// ── Çok pod R2b (2026-10-23, paket C1): Sistem Sağlığı KÜMEYİ doğru gösterir ─────────────────────────────────────────
describe('SystemHealth — çok pod (MP-34 / MP-35 / MP-37a / N1 / N4)', () => {
  const A = 'sitemonitor-6b7c9d-aaaaa-0000000a'
  const B = 'sitemonitor-6b7c9d-bbbbb-0000000b'
  const CLUSTER = {
    ...HEALTH,
    timestamp: '2026-09-27T05:00:00',
    served_by: A, served_by_pod: 'sitemonitor-6b7c9d-aaaaa',
    scheduler: { ...HEALTH.scheduler, instance_id: A, running_here: false, last_run_by_pod: 'sitemonitor-6b7c9d-bbbbb', status_source: 'cluster',
      sweep_leader: { owner: B, owner_pod: 'sitemonitor-6b7c9d-bbbbb', until: '2026-09-27T05:03:00', expired: false, held_by_me: false,
        renewer: true, last_sweep_tick: null },
      held_locks: [{ name: 'watchdog', state: 'HELD', until: '2026-09-27T05:02:00' }],
      round_claim_failures: 2, last_round_claim_failure: '2026-09-27T04:00:00', skipped_rounds: [{ round: 'nightly-cleanup', at: '2026-09-27T00:30:00' }] },
    cache_bus: { enabled: true, running: true, table_missing: false, applied_generation: 12, last_poll_ok_at: '2026-09-27T04:59:58', poll_failures: 0 },
    scan: { ...HEALTH.scan, last_run_kind: 'hourly', last_run_by_pod: 'sitemonitor-6b7c9d-bbbbb', source: 'cluster',
      runs: { hourly: { kind: 'hourly', last_run: '2026-09-27T04:00:00', total: 214, by_pod: 'sitemonitor-6b7c9d-bbbbb', finished_at: '2026-09-27T04:00:42' },
        stale: { kind: 'stale', last_run: '2026-09-27T03:55:00', total: 2, by_pod: 'sitemonitor-6b7c9d-aaaaa', finished_at: '2026-09-27T03:55:03' } } },
    heartbeat: { ...HEALTH.heartbeat, served_by: A, pods_total: 2, pods_live: 1, pods_silent: 1, pods: [
      { id: A, name: 'sitemonitor-6b7c9d-aaaaa', state: 'live', last_seen: '2026-09-27T04:59:00', minutes_since: 0 },
      { id: B, name: 'sitemonitor-6b7c9d-bbbbb', state: 'silent', last_seen: '2026-09-27T04:40:00', minutes_since: 19 } ] },
    domain_expiry: { source: 'NONE', alarm: true, reason: 'connect timed out', scope: 'cluster', observed_by: B,
      observed_by_pod: 'sitemonitor-6b7c9d-bbbbb', observed_at: '2026-09-27T04:00:00' },
  }
  const open = async (sec, data = CLUSTER) => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data })
    window.history.replaceState(null, '', `/?sec=${sec}`)
    await renderLoaded()
  }

  it('Küme kartı: lider pod KÜME etiketli; yanıtlayan pod lider değil; tutulan kilit, tur hataları, atlanan tur, önbellek yolu "bu pod" bölümünde', async () => {
    await open('sched')
    const card = document.querySelector('[data-card="cluster"]')
    expect(card).not.toBeNull()
    expect(card.querySelector('[data-slot="cluster-leader-pod"]').textContent).toContain('sitemonitor-6b7c9d-bbbbb')
    expect(card.querySelector('[data-slot="cluster-leader"] [data-slot="pod-chip"]')).toHaveAttribute('data-scope', 'cluster')
    const podPart = card.querySelector('[data-slot="cluster-this-pod"]')
    expect(podPart.querySelector('[data-slot="pod-chip"]')).toHaveAttribute('data-scope', 'pod')
    expect(podPart.querySelector('[data-slot="pod-chip"]').textContent).toContain('sitemonitor-6b7c9d-aaaaa')
    expect(podPart.querySelector('[data-slot="cluster-is-leader"]')).toHaveAttribute('data-value', 'false')
    expect(podPart.querySelector('[data-slot="cluster-held-locks"]').textContent).toContain('watchdog')
    expect(podPart.querySelector('[data-slot="cluster-round-failures"]').textContent).toContain('2')
    expect(podPart.querySelector('[data-slot="cluster-skipped-rounds"]').textContent).toContain('nightly-cleanup')
    expect(podPart.querySelector('[data-slot="cluster-cache-bus"]')).toHaveAttribute('data-level', 'ok')
    expect(podPart.querySelector('[data-slot="cluster-per-pod-note"]')).not.toBeNull()
  })

  it('kira okunamadı → Küme kartı "bilinmiyor" (yeşil değil)', async () => {
    await open('sched', { ...CLUSTER, scheduler: { ...CLUSTER.scheduler, sweep_leader: { error: 'db down' } } })
    const card = document.querySelector('[data-card="cluster"]')
    expect(card.querySelector('[data-kind="unknown"]')).not.toBeNull()
    expect(card.querySelector('[data-slot="cluster-leader-unknown"]')).not.toBeNull()
    expect(card.querySelector('[data-slot="cluster-is-leader"]')).toHaveAttribute('data-value', 'unknown')
  })

  it('yürütücü / havuz "Bu pod: <ad>"; zamanlayıcı / kilit / tarama "Küme"; tarama türleri ve koşturan pod', async () => {
    await open('sched')
    const scope = (card) => document.querySelector(`[data-card="${card}"] [data-slot="pod-chip"]`).getAttribute('data-scope')
    expect(scope('executor')).toBe('pod')
    expect(scope('pool')).toBe('pod')
    expect(scope('scheduler')).toBe('cluster')
    expect(scope('lock')).toBe('cluster')
    expect(scope('scan')).toBe('cluster')
    expect(document.querySelector('[data-card="executor"] [data-slot="pod-chip"]').textContent).toContain('sitemonitor-6b7c9d-aaaaa')
    const runs = [...document.querySelectorAll('[data-slot="scan-run"]')].map((r) => r.getAttribute('data-kind'))
    expect(runs).toEqual(['hourly', 'stale'])
    expect(document.querySelector('[data-card="scan"]').textContent).toContain('sitemonitor-6b7c9d-bbbbb')
  })

  it('tarama başka pod’da sürüyor: "Koşturan pod" + çalıştır düğmesi kapalı', async () => {
    await open('sched', { ...CLUSTER, scheduler: { ...CLUSTER.scheduler, running: true, running_on: B, running_on_pod: 'sitemonitor-6b7c9d-bbbbb' },
      lock: { held: true, locked_by: B, locked_by_pod: 'sitemonitor-6b7c9d-bbbbb', locked_until: '2026-09-27T05:03:00', held_by_me: false, expired: false } })
    expect(document.querySelector('[data-slot="sched-running-on"]').textContent).toContain('sitemonitor-6b7c9d-bbbbb')
    expect(document.querySelector('[data-slot="sched-elsewhere"]')).not.toBeNull()
    expect(screen.getByRole('button', { name: /Run Now|Şimdi Çalıştır/ })).toBeDisabled()
  })

  it('süresi dolmuş kilit satırı: "Kilitli" değil — serbest + açıklama + sahip', async () => {
    await open('sched', { ...CLUSTER, lock: { held: false, expired: true, locked_by: B, locked_by_pod: 'sitemonitor-6b7c9d-bbbbb', locked_until: '2026-09-27T03:00:00' } })
    const card = document.querySelector('[data-card="lock"]')
    expect(card.querySelector('[data-kind="free"]')).not.toBeNull()
    expect(card.querySelector('[data-slot="lock-expired"]').textContent).toContain('sitemonitor-6b7c9d-bbbbb')
  })

  it('"Şimdi çalıştır" yoklaması iki pod arasında gidip gelen yanıtlarda erken bitmez; küme kilidi bitince biter', async () => {
    await open('sched', HEALTH)
    const before = api.admin.getSystemHealth.mock.calls.length
    const live = (pod) => ({ success: true, data: { ...HEALTH, scheduler: { ...HEALTH.scheduler, running: true, running_here: pod === 'B' },
      lock: { held: true, locked_by: B, held_by_me: pod === 'B' } } })
    const answers = [live('A'), live('B'), live('A'), { success: true, data: HEALTH }]
    api.admin.getSystemHealth.mockImplementation(() => Promise.resolve(answers.length > 1 ? answers.shift() : answers[0]))
    vi.useFakeTimers()
    try {
      fireEvent.click(screen.getByRole('button', { name: /Run Now|Şimdi Çalıştır/ }))
      for (let i = 0; i < 3; i++) await act(async () => { await vi.advanceTimersByTimeAsync(2100) })
      expect(api.admin.getSystemHealth.mock.calls.length - before).toBe(3)   // canlı kilit boyunca yoklama sürüyor
      await act(async () => { await vi.advanceTimersByTimeAsync(2100) })   // kilit bitti → yoklama durur, tam yükleme
      const afterDone = api.admin.getSystemHealth.mock.calls.length
      await act(async () => { await vi.advanceTimersByTimeAsync(10_000) })
      expect(api.admin.getSystemHealth.mock.calls.length).toBe(afterDone)   // 2 sn yoklama artık yok
    } finally {
      vi.useRealTimers()
    }
  })

  it('heartbeat: Pod’lar kartı sessiz pod’u gösterir; genel bant "pod heartbeat göndermiyor" uyarısı (küme alarmı yok)', async () => {
    await open('heartbeat', { ...CLUSTER, domain_expiry: HEALTH.domain_expiry, scheduler: { ...CLUSTER.scheduler, skipped_rounds: [] } })
    const pods = [...document.querySelectorAll('[data-slot="hb-pod"]')]
    expect(pods.map((p) => p.getAttribute('data-state'))).toEqual(['live', 'silent'])
    expect(pods[1].textContent).toContain('sitemonitor-6b7c9d-bbbbb')
    expect(document.querySelector('[data-slot="hb-pods-live"]').textContent).toMatch(/1 (live|canlı) · 1 (silent|sessiz)/)
    expect(overall()).toHaveAttribute('data-level', 'warn')
    expect(overall().textContent).toMatch(/1 pod/)
  })

  it('heartbeat pod listesi okunamadı → "bilinmiyor" (hepsi canlı denmez)', async () => {
    await open('heartbeat', { ...CLUSTER, heartbeat: { ...CLUSTER.heartbeat, pods: null, pods_error: 'X', pods_silent: undefined } })
    expect(document.querySelector('[data-slot="hb-pods-unknown"]')).not.toBeNull()
  })

  it('RDAP kartı: kümedeki son gözlem ve gözlemleyen pod', async () => {
    await open('integrations')
    const card = document.querySelector('[data-card="domain"]')
    expect(card.querySelector('[data-slot="dom-observed-by"]').textContent).toContain('sitemonitor-6b7c9d-bbbbb')
    expect(card.querySelector('[data-slot="pod-chip"]')).toHaveAttribute('data-scope', 'cluster')
    expect(document.querySelector('[data-integration="domain"]')).toHaveAttribute('data-level', 'down')
  })

  it('JVM grafikleri ayrı istekten gelen pod’la etiketli; Metrikler sayfasına bağlantı; "Yanıtlayan pod" satırı', async () => {
    api.admin.getMetrics.mockResolvedValue({ success: true, data: METRICS, served_by: B, served_by_pod: 'sitemonitor-6b7c9d-bbbbb' })
    await open('sys')
    const sec = document.querySelector('[data-section="sys"]')
    const chips = [...sec.querySelectorAll('[data-slot="pod-chip"]')].map((c) => c.textContent)
    expect(chips.some((c) => c.includes('sitemonitor-6b7c9d-bbbbb'))).toBe(true)   // grafikler B'den
    expect(chips.some((c) => c.includes('sitemonitor-6b7c9d-aaaaa'))).toBe(true)   // bellek kartı A'dan (ana istek)
    expect(sec.querySelector('[data-slot="serving-pod"]').textContent).toContain('sitemonitor-6b7c9d-aaaaa')
    fireEvent.click(sec.querySelector('[data-slot="jvm-open-metrics"]'))
    await waitFor(() => expect(window.location.search).toContain('view=metrics'))
  })
})

describe('SystemHealth — Pod’lar kartı durmuş süreçleri kısaltır', () => {
  it('dağıtımla kapanan (durdu) süreçlerden yalnız en yeni 3’ü listelenir, kalanı sayı; durmuş süreç uyarı değil', async () => {
    const stopped = Array.from({ length: 5 }, (_, i) => ({ id: `sm-old${i}-0000000${i}`, name: `sm-old${i}`, state: 'stopped', last_seen: '2026-09-27T03:00:00' }))
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data: { ...HEALTH, heartbeat: { ...HEALTH.heartbeat, pods_live: 1, pods_silent: 0,
      pods: [{ id: 'sm-new-0000000a', name: 'sm-new', state: 'live', last_seen: '2026-09-27T04:59:00' }, ...stopped] } } })
    window.history.replaceState(null, '', '/?sec=heartbeat')
    await renderLoaded()
    const rows = [...document.querySelectorAll('[data-slot="hb-pod"]')]
    expect(rows.map((r) => r.getAttribute('data-state'))).toEqual(['live', 'stopped', 'stopped', 'stopped'])
    expect(document.querySelector('[data-slot="hb-pods-stopped-more"]').textContent).toMatch(/\+2/)
    expect(overall()).toHaveAttribute('data-level', 'ok')
  })
})

// ── İnceleme düzeltmeleri (2026-10-23, r2a-review-health H1–H5, D1) ────────────────────────────────────────────────────
describe('SystemHealth — inceleme H1–H5 / D1', () => {
  const A = 'sitemonitor-6b7c9d-aaaaa-0000000a'
  const BASE = { ...HEALTH, timestamp: '2026-09-27T05:00:00', served_by: A, served_by_pod: 'sitemonitor-6b7c9d-aaaaa',
    scheduler: { ...HEALTH.scheduler, status_source: 'cluster',
      sweep_leader: { owner: A, owner_pod: 'sitemonitor-6b7c9d-aaaaa', until: '2026-09-27T05:03:00', expired: false, held_by_me: true, renewer: true } },
    scan: { ...HEALTH.scan, source: 'cluster' } }
  const open = async (sec, data) => {
    api.admin.getSystemHealth.mockResolvedValue({ success: true, data })
    window.history.replaceState(null, '', sec ? `/?sec=${sec}` : '/')
    await renderLoaded()
  }

  it('H1: KPI kutucukları kapsamını söyler (bu pod / küme); başlıkta yanıtlayan pod; HTTP başka pod’dansa o da; sebep metninde pod adı', async () => {
    api.admin.getHttpMetrics.mockResolvedValue({ success: true, data: { ...HTTP, served_by_pod: 'sitemonitor-6b7c9d-bbbbb' } })
    await open(null, { ...BASE, memory: { ...BASE.memory, used_pct: 90 } })
    const scope = (k) => document.querySelector(`[data-kpi="${k}"] [data-slot="kpi-scope"]`).getAttribute('data-scope')
    expect(scope('memory')).toBe('pod')
    expect(scope('executor')).toBe('pod')
    expect(scope('http-ms')).toBe('pod')
    expect(scope('scheduler')).toBe('cluster')
    expect(scope('integrations')).toBe('cluster')
    const cap = document.querySelector('[data-slot="kpi-pods"]').textContent
    expect(cap).toContain('sitemonitor-6b7c9d-aaaaa')
    expect(cap).toContain('sitemonitor-6b7c9d-bbbbb')
    expect(overall().textContent).toMatch(/\(pod: sitemonitor-6b7c9d-aaaaa\)/)   // bellek sebebi pod'u söyler
  })

  it('H1: bellek kıvılcımı başka pod’un grafiğinden çizilmez', async () => {
    api.admin.getMetrics.mockResolvedValue({ success: true, data: METRICS, served_by_pod: 'sitemonitor-6b7c9d-bbbbb' })
    await open(null, BASE)
    expect(document.querySelector('[data-kpi="memory"] [data-slot="health-spark"]')).toBeNull()
    expect(document.querySelector('[data-kpi="http-ms"] [data-slot="health-spark"]')).not.toBeNull()
  })

  it('H2: küme tarama kaydı okunamadı (local) → tarama "Bilinmiyor" (yeşil "Tamam" değil), zamanlayıcı "Bu pod", KPI bilinmiyor', async () => {
    await open('sched', { ...BASE, scheduler: { ...BASE.scheduler, status_source: 'local', last_run: null },
      scan: { last_run: null, duration_ms: 0, total: 0, warnings: 0, errors: 0, source: 'local', runs: {} } })
    const scan = document.querySelector('[data-card="scan"]')
    expect(scan.querySelector('[data-kind="unknown"]')).not.toBeNull()
    expect(scan.textContent).not.toMatch(/\bOK\b|Tamam/)
    expect(document.querySelector('[data-card="scheduler"] [data-slot="pod-chip"]')).toHaveAttribute('data-scope', 'pod')
    expect(document.querySelector('[data-kpi="scheduler"]')).not.toHaveAttribute('data-tone', 'ok')
  })

  it('H3: Pod’lar kartı canlı pod yokken yeşil değil + açıklama (20.166.0’dan yükseltme)', async () => {
    await open('heartbeat', { ...BASE, heartbeat: { ...HEALTH.heartbeat, pods_live: 0, pods_silent: 0,
      pods: [{ id: 'sm-old-0000000e', name: 'sm-old', state: 'stopped', last_seen: '2026-09-27T03:00:00' }] } })
    expect(document.querySelector('[data-slot="hb-pods-live"]')).toHaveAttribute('data-tone', 'muted')
    expect(document.querySelector('[data-slot="hb-pods-none-live"]')).not.toBeNull()
  })

  it('H4 / H5: yoklaması düşen önbellek yolu uyarı; kilit durumları çevrili, LOST kartı uyarıya çeker', async () => {
    await open('sched', { ...BASE,
      cache_bus: { enabled: true, running: true, table_missing: false, applied_generation: 3, last_poll_ok_at: '2026-09-27T04:50:00', poll_failures: 300 },
      scheduler: { ...BASE.scheduler, held_locks: [{ name: 'watchdog', state: 'LOST', until: '2026-09-27T05:01:00' }, { name: 'quiet-digest', state: 'HELD' }] } })
    const card = document.querySelector('[data-card="cluster"]')
    expect(card.querySelector('[data-slot="cluster-cache-bus"]')).toHaveAttribute('data-level', 'warn')
    const locks = [...card.querySelectorAll('[data-slot="cluster-held-lock"]')]
    expect(locks.map((l) => l.getAttribute('data-state'))).toEqual(['LOST', 'HELD'])
    expect(locks[0].textContent).not.toMatch(/\bLOST\b/)       // ham enum basılmaz
    expect(locks[0].textContent).toMatch(/lost|kaybedildi/i)
    expect(card.querySelector('[data-kind="leader"]')).toHaveAttribute('data-tone', 'warning')
  })

  it('D1: yerine yenisi gelen pod nötr "yerine yenisi geldi" ve yeni pod’un adı', async () => {
    await open('heartbeat', { ...BASE, heartbeat: { ...HEALTH.heartbeat, pods_live: 1, pods_silent: 0, pods: [
      { id: 'sm-new-0000000a', name: 'sm-new', state: 'live', last_seen: '2026-09-27T04:59:00' },
      { id: 'sm-old-0000000b', name: 'sm-old', state: 'replaced', replaced_by: 'sm-new', last_seen: '2026-09-27T03:00:00' } ] } })
    const rows = [...document.querySelectorAll('[data-slot="hb-pod"]')]
    expect(rows.map((r) => r.getAttribute('data-state'))).toEqual(['live', 'replaced'])
    expect(rows[1].textContent).toContain('sm-new')
    expect(overall()).toHaveAttribute('data-level', 'ok')
  })
})
