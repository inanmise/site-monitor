import { describe, it, expect, vi, beforeEach } from 'vitest'
import { render, screen, waitFor, within } from './test-utils.jsx'

// İnceleme 2026-12-24 (Sistem Sağlığı ön yüz, bulgu 6 / 8 / 10 / 12 / 13 / 14): bölüm kartları modelin seviyelerini çizer,
// bilinmeyen hiçbir değer yeşil değildir, heartbeat şeridi kartla tazelenir ve dokunmatik hedefler 40 px'tir.

const { withApiFallback } = await vi.hoisted(() => import('./apiMock.js'))
vi.mock('../api/client', async () => {
  const actual = await vi.importActual('../api/client')
  return { ...actual, api: withApiFallback({ admin: { getHeartbeatTimeline: vi.fn(), evaluateWatchdog: vi.fn(), testWatchdog: vi.fn() } }) }
})
vi.mock('../components/admin/MiniChart', () => ({ default: () => null }))

import { api } from '../api/client'
import SchedulerSection from '../components/admin/health/SchedulerSection.jsx'
import HeartbeatSection from '../components/admin/health/HeartbeatSection.jsx'
import WatchdogSection from '../components/admin/health/WatchdogSection.jsx'
import IntegrationsSection from '../components/admin/health/IntegrationsSection.jsx'
import SystemSection from '../components/admin/health/SystemSection.jsx'
import { HealthKpiGrid, HealthStatusBanner } from '../components/admin/health/HealthStatusBanner.jsx'
import { SectionError, SysCard } from '../components/admin/health/HealthParts.jsx'
import { deriveKpis } from '../components/admin/health/healthModel.js'
import { checkState } from '../components/admin/health/watchdogModel.js'

const t = (k, ...a) => (a.length ? `${k}:${a.join(',')}` : k)
const card = (c, key) => c.querySelector(`[data-slot="sys-card"][data-card="${key}"]`)

function sched(health) {
  return render(<SchedulerSection t={t} health={health} isAdmin={false} poolLastRefreshed={null} poolRefreshing={false}
    onRefreshPool={() => {}} triggering={false} onForceRun={() => {}} releasing={false} onForceRelease={() => {}} />)
}

describe('SchedulerSection — kart tonları modelin seviyelerinden (bulgu 10, 13)', () => {
  it('havuz %80 doluyken rozet UYARI (eski kart %80\'i yeşil çiziyordu); 250 ms DB süresi sağlıklı (bant gibi)', () => {
    const { container } = sched({ pool: { max_size: 30, active: 24, idle: 6, total: 30, waiting: 0 }, db_ms: 250, scan: { last_run: '2026-12-24T08:00:00' } })
    const badge = within(card(container, 'pool')).getByText('24 / 30')
    expect(badge).toHaveAttribute('data-tone', 'warning')
    expect(badge).toHaveAttribute('data-level', 'warn')
    const ms = container.querySelector('[data-slot="pool-db-ms"]')
    expect(ms).toHaveAttribute('data-level', 'ok')
    expect(ms.className).toContain('text-success')
  })

  it('500 ms ve üstü DB süresi uyarı; ölçüm yoksa satır çizilmez', () => {
    const { container, unmount } = sched({ pool: { max_size: 30, active: 2, idle: 28, total: 30, waiting: 0 }, db_ms: 640 })
    expect(container.querySelector('[data-slot="pool-db-ms"]')).toHaveAttribute('data-level', 'warn')
    expect(within(card(container, 'pool')).getByText('2 / 30')).toHaveAttribute('data-tone', 'success')
    unmount()
    const r2 = sched({ pool: { max_size: 30, active: 2, idle: 28, total: 30, waiting: 0 } })
    expect(r2.container.querySelector('[data-slot="pool-db-ms"]')).toBeNull()
  })

  it('yürütücü: kuyruk boş ama CallerRuns > 0 → rozet uyarı (eski kart yeşildi)', () => {
    const { container } = sched({ executor_pool: { queue_size: 0, queue_capacity: 100, caller_runs: 3, active_count: 1, pool_size: 4 } })
    const badge = card(container, 'executor').querySelector('[data-slot="badge"][data-level]')
    expect(badge).toHaveAttribute('data-level', 'warn')
    expect(badge).toHaveAttribute('data-tone', 'warning')
  })

  it('tarama verisi yoksa / hiç koşu yoksa rozet "Bilinmiyor" (yeşil "Tamam" değil); koşu varsa Tamam', () => {
    const { container, unmount } = sched({ scheduler: { running: false } })
    const scanCard = card(container, 'scan')
    expect(scanCard.querySelector('[data-kind="unknown"]')).toHaveTextContent('health.stUnknown')
    expect(within(scanCard).queryByText('health.stOk')).toBeNull()
    unmount()
    const r2 = sched({ scheduler: { running: false }, scan: { source: 'cluster', last_run: null } })
    expect(card(r2.container, 'scan').querySelector('[data-kind="unknown"]')).not.toBeNull()
    r2.unmount()
    const r3 = sched({ scheduler: { running: false }, scan: { source: 'cluster', last_run: '2026-12-24T08:00:00' } })
    expect(within(card(r3.container, 'scan')).getByText('health.stOk')).toHaveAttribute('data-tone', 'success')
  })
})

describe('HeartbeatSection — bilinmeyen sinyal, şerit tazeleme, lejant (bulgu 6, 14)', () => {
  beforeEach(() => {
    api.admin.getHeartbeatTimeline.mockReset()
    api.admin.getHeartbeatTimeline.mockResolvedValue({ success: true, data: { buckets: [{ start: '2026-12-24T08:00:00', received: 60, expected: 60 }] } })
  })
  const hbProps = { t, isAdmin: false, refreshing: false, onRefresh: () => {}, onOpenHistory: () => {} }

  it('okunamayan heartbeat gri "Bilinmiyor" — kırmızı "alarm" yazmaz', async () => {
    const { container } = render(<HeartbeatSection {...hbProps} heartbeat={{ error: 'okunamadı' }} />)
    const sig = container.querySelector('[data-slot="hb-signal"]')
    expect(sig).toHaveAttribute('data-level', 'unknown')
    expect(sig).toHaveTextContent('health.hbUnknown')
    expect(screen.queryByText('health.hbAlarm')).toBeNull()
    expect(card(container, 'heartbeat')).not.toHaveAttribute('data-alarm')
    await waitFor(() => expect(api.admin.getHeartbeatTimeline).toHaveBeenCalled())
  })

  it('gerçek alarmda kırmızı uyarı kalır', async () => {
    const { container } = render(<HeartbeatSection {...hbProps} heartbeat={{ alarm: true, minutes_since: 12 }} />)
    expect(container.querySelector('[data-slot="hb-signal"]')).toHaveAttribute('data-level', 'down')
    expect(card(container, 'heartbeat')).toHaveAttribute('data-alarm', 'true')
    await waitFor(() => expect(api.admin.getHeartbeatTimeline).toHaveBeenCalled())
  })

  it('lejant çizilen her rengi söyler — turuncu "az" kovası dahil', async () => {
    const { container } = render(<HeartbeatSection {...hbProps} heartbeat={{ minutes_since: 0, last_heartbeat: 'a' }} />)
    const legend = container.querySelector('[data-slot="hb-legend"]')
    expect([...legend.querySelectorAll('[data-leg]')].map((s) => s.getAttribute('data-leg'))).toEqual(['ok', 'partial', 'low', 'missing'])
    expect(within(legend).getByText('health.hbLegLow')).toBeInTheDocument()
    await waitFor(() => expect(api.admin.getHeartbeatTimeline).toHaveBeenCalled())
  })

  it('yeni son sinyal geldiğinde şerit yeniden okunur; bu okuma düşerse eski şerit uyarıyla kalır', async () => {
    const { container, rerender } = render(<HeartbeatSection {...hbProps} heartbeat={{ minutes_since: 0, last_heartbeat: '2026-12-24T08:00:00' }} />)
    await screen.findByTestId('hb-strip')
    expect(api.admin.getHeartbeatTimeline).toHaveBeenCalledTimes(1)
    api.admin.getHeartbeatTimeline.mockRejectedValueOnce(new Error('Failed to fetch'))
    rerender(<HeartbeatSection {...hbProps} heartbeat={{ minutes_since: 0, last_heartbeat: '2026-12-24T08:01:00' }} />)
    await waitFor(() => expect(api.admin.getHeartbeatTimeline).toHaveBeenCalledTimes(2))
    await waitFor(() => expect(container.querySelector('[data-slot="hb-strip-stale"]')).not.toBeNull())
    expect(screen.getByTestId('hb-strip')).toBeInTheDocument()   // eski şerit silinmedi
    expect(screen.queryByText('health.loadErrorTitle')).toBeNull()
  })

  it('aynı son sinyalle yeniden çizim yeni okuma yapmaz', async () => {
    const hb = { minutes_since: 0, last_heartbeat: '2026-12-24T08:00:00' }
    const { rerender } = render(<HeartbeatSection {...hbProps} heartbeat={hb} />)
    await screen.findByTestId('hb-strip')
    rerender(<HeartbeatSection {...hbProps} heartbeat={{ ...hb }} refreshing />)
    await screen.findByTestId('hb-strip')
    expect(api.admin.getHeartbeatTimeline).toHaveBeenCalledTimes(1)
  })

  it('Yenile düğmesi canRefresh=false iken çizilmez (global yönetici olsa da)', async () => {
    const { container } = render(<HeartbeatSection {...hbProps} isAdmin canRefresh={false} heartbeat={{ minutes_since: 0 }} />)
    expect(within(card(container, 'heartbeat')).queryByRole('button', { name: 'sys.poolRefresh' })).toBeNull()
    await waitFor(() => expect(api.admin.getHeartbeatTimeline).toHaveBeenCalled())
  })
})

describe('WatchdogSection — okuma düştüğünde eski veri "güncel" gibi durmaz (bulgu 3)', () => {
  const data = { status: 'UP', enabled: true, channels: {}, checks: [{ key: 'database', label: 'Veritabanı', status: 'OK', last_result: 'OK', severity: 'HIGH' }] }
  it('veri + hata → uyarı bandı; yalnız veri → bant yok', () => {
    const { container, rerender } = render(<WatchdogSection t={t} data={data} error={null} canAct={false} globalAdmin={false} onChanged={() => {}} />)
    expect(container.querySelector('[data-slot="watchdog-stale"]')).toBeNull()
    rerender(<WatchdogSection t={t} data={data} error="okunamadı" canAct={false} globalAdmin={false} onChanged={() => {}} />)
    const stale = container.querySelector('[data-slot="watchdog-stale"]')
    expect(stale).toHaveTextContent('wd.loadError')
    expect(stale).toHaveTextContent('health.staleData')
  })

  it('checkState: durum da son sonuç da yoksa BİLİNMİYOR (yeşil değil)', () => {
    expect(checkState({ key: 'database' })).toBe('unknown')
    expect(checkState({ key: 'database', status: 'OK' })).toBe('ok')
    expect(checkState({ key: 'database', last_result: 'OK' })).toBe('ok')
  })
})

describe('IntegrationsSection — push özeti okunamazsa sayılar "—" (bulgu 12)', () => {
  it('pushKpi yok → uyarı bandı + "—", "0 / 0" yazmaz', () => {
    const { container } = render(<IntegrationsSection t={t} health={{ weekly_availability: { enabled: false } }} pushKpi={null} configChecks={null}
      globalAdmin={false} smtpPeriod="7d" onSmtpPeriod={() => {}} pushPeriod="24h" onPushPeriod={() => {}}
      onOpenSmtp={() => {}} onOpenPush={() => {}} onOpenWeeklyLogs={() => {}} />)
    expect(container.querySelector('[data-slot="push-unavailable"]')).not.toBeNull()
    expect(container.querySelector('[data-slot="push-sent"]')).toHaveTextContent('—')
    expect(container.querySelector('[data-slot="push-sent"]')).not.toHaveTextContent('0 / 0')
  })
})

describe('SystemSection — bellek yüzdesi okunamazsa gri "—" (bulgu 13)', () => {
  it('used_pct yok → rozet bilinmiyor, yeşil değil', () => {
    const { container } = render(<SystemSection t={t} health={{ build: { version: '1.0.0' }, memory: { used_mb: 100, free_mb: 50 } }}
      metrics={[]} onRetry={() => {}} onOpenChart={() => {}} />)
    const badge = container.querySelector('[data-slot="mem-badge"]')
    expect(badge).toHaveAttribute('data-level', 'unknown')
    expect(badge).toHaveAttribute('data-tone', 'muted')
    expect(badge).toHaveTextContent('—')
  })

  it('used_pct 40 → sağlıklı yeşil', () => {
    const { container } = render(<SystemSection t={t} health={{ build: { version: '1.0.0' }, memory: { used_pct: 40, used_mb: 400, free_mb: 600 } }}
      metrics={[]} onRetry={() => {}} onOpenChart={() => {}} />)
    expect(container.querySelector('[data-slot="mem-badge"]')).toHaveAttribute('data-tone', 'success')
  })
})

describe('HealthKpiGrid — bilinmeyen entegrasyon ve sinyal (bulgu 5, 6)', () => {
  const grid = (kpis) => render(<HealthKpiGrid t={t} kpis={kpis} onGoSection={() => {}} sectionLabel={(s) => s} />)
  const kpi = (c, key) => c.querySelector(`[data-kpi="${key}"]`)

  it('hiçbir entegrasyon okunamadıysa değer "—" ve "okunamadı" alt yazısı; ton yeşil değil', () => {
    const kpis = deriveKpis({ health: { smtp: null, weekly_availability: { enabled: false } }, httpMetrics: null, metrics: null, pushKpi: null })
    const { container } = grid(kpis)
    const el = kpi(container, 'integrations')
    expect(el).toHaveTextContent('—')
    expect(el).not.toHaveTextContent('0 / 0')
    expect(el).toHaveTextContent('health.kpiIntegrationsUnknown')
    expect(el.getAttribute('data-tone')).not.toBe('ok')
  })

  it('heartbeat okunamadıysa çalışma süresi alt yazısı "Bilinmiyor" — "alarm" değil', () => {
    const kpis = deriveKpis({ health: { heartbeat: { error: 'x' } }, httpMetrics: null, metrics: null, pushKpi: null })
    const { container } = grid(kpis)
    const el = kpi(container, 'uptime')
    expect(el).toHaveTextContent('health.hbUnknown')
    expect(el).not.toHaveTextContent('health.hbAlarm')
  })
})

describe('Dokunmatik hedefler 40 px (bulgu 8)', () => {
  it('genel bant: duraklat / yenile düğmeleri ve bölüme git düğmesi pointer-coarse ile büyür', () => {
    const { container } = render(<HealthStatusBanner t={t} level="warn" reasons={[{ level: 'warn', code: 'loadPart', section: 'watchdog', args: ['watchdog'] }]}
      lastChecked={new Date()} paused={false} onTogglePause={() => {}} onRefresh={() => {}} refreshing={false}
      onGoSection={() => {}} sectionLabel={(s) => s} />)
    for (const name of ['health.pause', 'health.refreshNow']) {
      const btns = within(container).getAllByRole('button', { name })
      expect(btns.length).toBeGreaterThan(0)
      btns.forEach((b) => expect(b.className).toContain('pointer-coarse:size-10'))
    }
    const go = container.querySelectorAll('[data-slot="reason-go"]')
    expect(go.length).toBeGreaterThan(0)
    go.forEach((b) => expect(b.className).toContain('pointer-coarse:h-10'))
  })

  it('bölüm hata bloğundaki "Tekrar dene" pointer-coarse ile 40 px', () => {
    render(<SectionError t={t} onRetry={() => {}} />)
    const retry = screen.getAllByRole('button').find((b) => /retry|Tekrar|health/i.test(b.textContent))
    expect(retry.className).toContain('pointer-coarse:h-10')
  })
})

describe('SysCard — başlık kırpılmaz (2026-12-24, ad ve uzun metin kuralı)', () => {
  it('uzun başlık sararak tam görünür: truncate yok, overflow-wrap anywhere', () => {
    const LONG = 'Zamanlayıcı kilidi ve dağıtık tarama liderliği durumu — çok uzun bir başlık metni (Küme)'
    const { container } = render(<SysCard title={LONG} cardKey="x" right={<span>R</span>}>gövde</SysCard>)
    const h3 = container.querySelector('[data-slot="sys-card"] h3')
    expect(h3).toHaveTextContent(LONG)
    expect(h3.className).not.toMatch(/\btruncate\b/)
    expect(h3.className).toContain('[overflow-wrap:anywhere]')
  })
})
