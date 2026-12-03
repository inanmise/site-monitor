// Güvenilir erişilebilirlik (R1, 2026-12-03) — gerçek tarayıcıda.
//
// Durum Sayfası: hizmet satırının altında 90 günlük şerit (sunucu tonu; "veri yok" gri), güne dokununca gün metni
// (yüzde, planlı bakım, kesinti alarmı), "Ayrıntı" penceresi (7 / 30 / 90, bakım saati, takımın olayı, izleme listesi);
// "Bu oran nasıl hesaplandı?" açıklaması dokununca açılır. İzleme Panosu: "Durum İzleme" türü kartı + satırı.
// Telefon (390, dokunmatik), tablet (768, dokunmatik), dizüstü (1280): taşma yok, uzun adlar kesilmez, hedefler ≥ 40 px.
import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { GATE_VIEWPORTS, expectLayout, pageOverflow, json } from './support/gateChecks.js'

const LONG_SERVICE = 'Ödeme Geçidi ve Mobil Ödeme Platformu (Kurumsal + Bireysel Kanallar)'
const LONG_TEAM = 'Altyapı ve Ağ Operasyonları Takımı (Kurumsal Uygulamalar)'

const pad = (n) => String(n).padStart(2, '0')
/** Bugünün İstanbul tarihi. */
function istToday() {
  const d = new Date(Date.now() + 3 * 3_600_000)
  return `${d.getUTCFullYear()}-${pad(d.getUTCMonth() + 1)}-${pad(d.getUTCDate())}`
}
function addDays(ymd, n) {
  const [y, m, d] = ymd.split('-').map(Number)
  return new Date(Date.UTC(y, m - 1, d + n)).toISOString().slice(0, 10)
}
const iso = (msAgo) => new Date(Date.now() - msAgo).toISOString().slice(0, 19)

/** 90 günlük geçmiş: ilk 10 gün veri yok, her 9. gün hedef altı, her 13. gün 1 puandan fazla altta, 3 gün bakım. */
function history() {
  const to = istToday()
  const from = addDays(to, -89)
  const days = []
  let tones = ''
  for (let i = 0; i < 90; i++) {
    if (i < 10) { days.push(null); tones += 'n'; continue }
    if (i % 13 === 0) { days.push(97.5); tones += 'b'; continue }
    if (i % 9 === 0) { days.push(99.4); tones += 'w'; continue }
    days.push(100); tones += 'o'
  }
  return { from, to, days, tones, maint_hours: { 40: 3, 41: 2, 88: 1 }, alarms: { 26: 2, 39: 1 },
    uptime_30d: 99.71, uptime_90d: 99.42, maint_hours_90d: 6 }
}

function statusPage() {
  const svc = (o) => ({ ungrouped: false, monitors_total: 3, monitors_active: 3, up: 3, degraded: 0, down: 0, maintenance: 0, unknown: 0,
    paused: 0, types: ['http', 'ping'], since: null, maintenance_until: null, uptime_7d: 99.97, monitors_visible: false, ...o })
  const services = [
    svc({ key: '1|ödeme', name: LONG_SERVICE, team_id: 1, team_name: LONG_TEAM, state: 'partial_outage', down: 1, up: 2, since: iso(25 * 60000),
      uptime_7d: 98.41, monitors_visible: true, history: history(),
      monitors: [{ name: 'raporlama-ve-analitik-platformu.ic-servisler.example.com/health/readiness', type: 'http', status: 'down' },
        { name: 'odeme ping', type: 'ping', status: 'up' }] }),
    svc({ key: '1|ağ', name: 'Çekirdek Ağ ve Veri Merkezi Bağlantıları', team_id: 1, team_name: LONG_TEAM, state: 'operational',
      history: { ...history(), alarms: null } }),
  ]
  return {
    generated_at: iso(30_000),
    overall: { state: 'partial_outage', services_total: services.length,
      by_state: { no_data: 0, operational: 1, maintenance: 0, degraded: 0, partial_outage: 1, major_outage: 0 },
      monitors_active: 6, monitors_down: 1, monitors_degraded: 0, monitors_maintenance: 0, active_incidents: 1, active_maintenance: 0, upcoming_maintenance: 0 },
    services,
    incidents: {
      active: [{ id: 11, title: 'Ödeme onaylarında gecikme — 3D Secure doğrulaması zaman aşımına uğruyor', severity: 'HIGH', status: 'INVESTIGATING',
        started_at: iso(50 * 60000), services: [LONG_SERVICE], team_id: 1, team_name: LONG_TEAM }],
      active_total: 1, active_visible: 1, active_hidden: 0, resolved: [], resolved_total: 0, resolved_visible: 0, resolved_hidden: 0, days: 7,
    },
    maintenance: { active: [], active_total: 0, active_hidden: 0, upcoming: [], upcoming_total: 0, upcoming_hidden: 0, days: 7 },
    uptime: { available: true, days: 7, from: addDays(istToday(), -7), to: addDays(istToday(), -1), source: 'daily_rollup',
      maintenance_excluded: true, history_days: 90, history_from: addDays(istToday(), -89), history_to: istToday(),
      history_source: 'hourly_rollup', sla_target: 99.9 },
  }
}

function overview() {
  const type = (t, o = {}) => ({ type: t, total: 2, active: 2, paused: 0, inventory_inactive: 0, deleted: 0, down: 0, stale: 0, unknown: 0,
    checks_window: 48, failed_window: 0, success_rate_window: 100, avg_response_ms_window: 140, open_alerts: 0, open_critical: 0,
    resolved_window: 0, last_checked_at: iso(60_000), ...o })
  const row = (t, id, name, o = {}) => ({ type: t, id, name, target: name, team_id: 1, team_name: 'Takım A', active: true, deleted: false,
    standalone: null, inventory_inactive: false, status: 'up', last_checked_at: iso(60_000), last_ok: true, response_ms: 120,
    avg_response_ms_window: 130, last_error: null, interval_seconds: 300, open_alerts: 0, open_alert_level: null, open_since: null,
    open_acknowledged: false, checks_window: 24, failed_window: 0, success_rate_window: 100, ...o })
  const types = [type('http'), type('uptime', { down: 1, open_alerts: 1, open_critical: 1, failed_window: 2, success_rate_window: 95.8,
    interval: 3600 })]
  const monitors = [row('http', 1, 'https://www.example.com/'), row('http', 2, 'https://api.example.com/'),
    row('uptime', 70, 'raporlama-ve-analitik-platformu.ic-servisler.example.com', { status: 'down', last_ok: false, open_alerts: 1,
      open_alert_level: 'CRITICAL', open_since: iso(3_600_000), failed_window: 2, success_rate_window: 91.7, interval_seconds: 3600, team_name: LONG_TEAM, team_id: 2 }),
    row('uptime', 71, 'www.example.com', { interval_seconds: 3600 })]
  const totals = { total: 4, active: 4, paused: 0, inventory_inactive: 0, deleted: 0, down: 1, stale: 0, unknown: 0, checks_window: 96,
    failed_window: 2, open_alerts: 1, open_critical: 1, resolved_window: 0, last_checked_at: iso(60_000), success_rate_window: 97.9 }
  return { generated_at: iso(0), window_hours: 24, totals, types, monitors }
}

async function mock(page) {
  await mockApi(page, { role: 'ADMIN', globalAdmin: true, teamIds: [1] })
  await page.route((u) => new URL(u).pathname === '/api/status-page', (route) => route.fulfill(json({ success: true, data: statusPage() })))
  await page.route((u) => new URL(u).pathname === '/api/monitoring/overview', (route) => route.fulfill(json({ success: true, data: overview() })))
}

for (const vp of GATE_VIEWPORTS) {
  test.describe(`Güvenilir erişilebilirlik — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('Durum Sayfası: 90 günlük şerit, gün seçimi, açıklama ve ayrıntı penceresi', async ({ page }) => {
      test.setTimeout(150_000)
      await mock(page)
      await page.goto('/?tab=status')
      const strips = page.locator('[data-slot="sp-hist-strip"]')
      await expect(strips.first()).toBeVisible({ timeout: 60_000 })
      await expect(strips).toHaveCount(2)
      const first = strips.first()
      await expect(first).toHaveAttribute('data-days', '90')
      // Ton sunucudan: veri yok gri, hedef altı ayrı; ilk 10 gün "none"
      const tiles = first.locator('[data-slot="sp-hist-day"]')
      await expect(tiles).toHaveCount(90)
      await expect(tiles.nth(0)).toHaveAttribute('data-tone', 'none')
      await expect(tiles.nth(13)).toHaveAttribute('data-tone', 'bad')
      await expect(tiles.nth(18)).toHaveAttribute('data-tone', 'warn')
      await expect(tiles.nth(40)).toHaveAttribute('data-maint', 'true')
      // "veri yok" kutucuğu yeşil değil
      const noneBg = await tiles.nth(0).evaluate((el) => getComputedStyle(el).backgroundColor)
      const okBg = await tiles.nth(11).evaluate((el) => getComputedStyle(el).backgroundColor)
      expect(noneBg).not.toBe(okBg)

      // Bir güne dokun: o günün metni (bakım + alarm)
      const box = await first.boundingBox()
      const at = (i) => box.x + (i + 0.5) * (box.width / 90)
      await page.mouse.click(at(40), box.y + box.height / 2)
      const readout = page.locator('[data-slot="sp-hist-readout"]').first()
      await expect(readout).toContainText('3 h planned maintenance')
      await expect(tiles.nth(40)).toHaveAttribute('data-selected', 'true')
      await page.mouse.click(at(26), box.y + box.height / 2)
      await expect(readout).toContainText('2 outage alarms')
      // Klavye: End = bugün
      await first.focus()
      await page.keyboard.press('End')
      await expect(readout).toContainText('today, up to now')
      // Alarmları okunamayan hizmet "okunamadı" der, 0 demez
      const second = strips.nth(1)
      await second.focus()
      await page.keyboard.press('End')
      await expect(page.locator('[data-slot="sp-hist-readout"]').nth(1)).toContainText('outage alarms could not be read')

      // Açıklama dokununca açılır
      await page.locator('[data-slot="sp-hist"] [data-slot="availability-hint"]').first().click()
      const explain = page.locator('[data-slot="availability-explain"]')
      await expect(explain).toBeVisible()
      await expect(explain).toContainText('planned maintenance')
      await expect(explain.locator('[data-key="avail.how.win.status90"]')).toBeVisible()
      await page.keyboard.press('Escape')
      await expect(explain).toHaveCount(0)

      await expectLayout(page, '[data-slot="sp-hist"]', { touch: vp.touch, label: `şerit @${vp.name}` })

      // Ayrıntı penceresi
      await page.locator('[data-slot="sp-hist-details"]').first().click()
      const dlg = page.locator('[data-slot="sp-detail"]')
      await expect(dlg).toBeVisible()
      await expect(dlg).toContainText(LONG_SERVICE)
      await expect(dlg.locator('[data-slot="sp-detail-stat"][data-key="90"]')).toContainText('99.42')
      await expect(dlg.locator('[data-slot="sp-detail-stat"][data-key="m"]')).toContainText('6')
      await expect(dlg.locator('[data-slot="sp-detail-incidents"]')).toContainText('3D Secure')
      await expect(dlg.locator('[data-slot="sp-detail-monitors"]')).toContainText('raporlama-ve-analitik-platformu')
      await expectLayout(page, '[data-slot="sp-detail"]', { touch: vp.touch, label: `ayrıntı @${vp.name}` })
      const dbox = await dlg.boundingBox()
      expect(dbox.x).toBeGreaterThanOrEqual(-1)
      expect(dbox.x + dbox.width).toBeLessThanOrEqual(vp.width + 1)
      await page.keyboard.press('Escape')
      await expect(dlg).toHaveCount(0)
      expect(await pageOverflow(page)).toBeLessThanOrEqual(1)
      // Lejant hedefi sunucudan (tek takım → grup varsayılan açık, iki şerit de görünür)
      await expect(page.locator('[data-slot="sp-hist-legend"]')).toContainText('99.9')
    })

    test('İzleme Panosu: Durum İzleme türü kartı ve satırı', async ({ page }) => {
      test.setTimeout(150_000)
      await mock(page)
      await page.goto('/?tab=monitoring&mo_open=kpis,types')
      const card = page.locator('[data-slot="mo-type-card"][data-type="uptime"]')
      await expect(card).toBeVisible({ timeout: 60_000 })
      await expect(card).toContainText('95.8')
      const row = page.locator('[data-slot="mo-row"][data-type="uptime"]').first()
      await expect(row).toBeVisible()
      await expect(row).toContainText('raporlama-ve-analitik-platformu.ic-servisler.example.com')
      await expectLayout(page, '[data-slot="mo-type-card"][data-type="uptime"]', { touch: vp.touch, label: `tür kartı @${vp.name}` })
      expect(await pageOverflow(page)).toBeLessThanOrEqual(1)
    })
  })
}
