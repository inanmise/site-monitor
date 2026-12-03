// Hızlı müdahale paketi İ1 (2026-12-03) — gerçek tarayıcıda 390 (dokunmatik) / 768 (dokunmatik) / 1280:
//   - alarm penceresi: "Şu an" kartı (son kontrol + Şimdi kontrol et), aynı hedefte açık alarmlar, arıza sınıfı, "Bakıma al"
//     (önizleme → not → MEVCUT /maintenance/quick ucu); taşma yok, metin kırpılmaz, dokunma hedefleri ≥ 40 px;
//   - izleme kartı: "Bakıma al" ikonu kart eylem satırında, dokunmatikte ≥ 40 px, kart ızgarası taşmaz;
//   - grafik: tüm türlerde alarm dönemi + değişiklik işareti (burada ping).
// API mock'lu — bildirim / kontrol / bakım gerçekte yapılmaz.
import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { GATE_VIEWPORTS, expectLayout, expectInViewport, json } from './support/gateChecks.js'

const SHOTS = 'C:/Users/7636/AppData/Local/Temp/claude/09fb01d3644bf6b9/3072f190-74bf-4967-b357-7222e84097a2/scratchpad/i1-shots'
const ago = (ms) => new Date(Date.now() - ms).toISOString().slice(0, 19)
const LONG_URL = 'https://odeme-servisleri-yedek-bolge-2.cok-uzun-bir-alt-alan-adi.example.com/'
const LONG_NAME = 'Ödeme servisleri yedek bölge 2 — Dijital Kanallar Mobil Bankacılık (Teknoloji / Kanal Yönetimi)'
const LONG_TEAM = 'Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi (Teknoloji / Kanal Yönetimi)'

const ALERT = {
  id: 501, domain: LONG_URL, alert_type: 'HTTP_DOWN', alert_level: 'CRITICAL', resolved: false, acknowledged: false,
  created_at: ago(40 * 60_000), team_id: 1, team_name: LONG_TEAM, act_scope: true, notify_scope: true,
  message: 'HTTP 503 Service Unavailable — yük dengeleyici arka uç havuzu boş',
  monitor_ref: { name: LONG_NAME, type: 'http', tab: 'http', monitor_id: 101 },
}
const LIVE = {
  success: true, resolved: false,
  monitor_ref: { name: LONG_NAME, type: 'http', tab: 'http', monitor_id: 101 },
  live: { status: 'down', last_check_at: ago(60_000), failure_label: 'Bağlantı reddedildi (Bağlantı aşaması)',
    error_short: 'Connection refused: connect — upstream odeme-servisleri-yedek-bolge-2 arka uç havuzu boş, sağlık denetimi başarısız' },
  can_check: true,
  related_open: [
    { id: 502, alert_type: 'HTTP_SLOW', alert_level: 'WARNING', created_at: ago(30 * 60_000), acknowledged: true },
    { id: 503, alert_type: 'ACCESSIBILITY', alert_level: 'HIGH', created_at: ago(20 * 60_000), acknowledged: false },
  ],
  failure_class: { code: 'CONNECT_REFUSED', label: 'Bağlantı reddedildi', phase: 'Bağlantı',
    first_step: 'Hizmetin çalıştığını ve portun dinlendiğini kontrol edin; güvenlik duvarı ya da yük dengeleyici kuralını gözden geçirin.' },
  confirm_info: { confirm_attempts: 3, confirm_interval_ms: 30000, recovery_checks: 3, recovery_interval_ms: 60000 },
}
// İ1 inceleme M1: kesinti olmayan tür (yavaşlık) — sağlıklı son kontrol "Kontrol çalıştı" (nötr) + yanıt süresi
const SLOW = { ...ALERT, id: 504, alert_type: 'HTTP_SLOW', alert_level: 'WARNING', message: 'Yanıt süresi eşiği aşıldı (2000 ms)' }
const LIVE_SLOW = {
  success: true, resolved: false,
  monitor_ref: { name: LONG_NAME, type: 'http', tab: 'http', monitor_id: 101 },
  live: { status: 'ran', last_check_at: ago(45_000), response_ms: 2481 },
  can_check: true,
}
const PREVIEW = {
  success: true, data: {
    can_start: true, max_minutes: 43200, keys: [LONG_URL],
    affected: [
      { type: 'http', id: 101, name: LONG_NAME, target: LONG_URL },
      { type: 'keyword', id: 211, name: 'Ödeme sayfası içerik doğrulaması (kampanya bandı ve ödeme düğmesi)', target: LONG_URL },
    ],
    affected_total: 2, hidden_count: 1, affected_capped: false, active: [],
  },
}
const PERMS = {
  success: true,
  data: {
    'maintenance.manage': { view: true, edit: true }, 'maintenance.view': { view: true },
    'alerts.read': { view: true }, 'alerts.actions': { execute: true },
    'monitoring.read': { view: true }, 'monitoring.trigger': { execute: true }, 'monitoring.crud': { view: true, edit: true },
  },
  scope: { global_admin: true, monitoring_all: true, noc_operator: false, noc_console: false },
}

async function routes(page) {
  const sink = { quick: [], preview: 0, check: 0, live: 0 }
  await mockApi(page, { role: 'ADMIN', globalAdmin: true, teamIds: [1] })
  // Sonra kaydedilen yol öncelikli: izinler + kapsam (Bakıma al düğmesi yalnız sunucu kabul edecekse çizilir)
  await page.route((u) => new URL(u).pathname === '/api/me/permissions', (r) => r.fulfill(json(PERMS)))
  await page.route((u) => new URL(u).pathname.startsWith('/api/admin/alerts'), async (route) => {
    const p = new URL(route.request().url()).pathname
    if (p === '/api/admin/alerts') {
      return route.fulfill(json({ success: true, data: [ALERT, SLOW], total: 2, type_counts: { HTTP_DOWN: 1, HTTP_SLOW: 1 },
        level_counts: { CRITICAL: 1, WARNING: 1 }, unacked_total: 2, stale_total: 0, stale_hours: 24, can_act: true, noc_can_write: false }))
    }
    if (p === '/api/admin/alerts/501') return route.fulfill(json({ success: true, data: ALERT }))
    if (p === '/api/admin/alerts/501/live-context') { sink.live++; return route.fulfill(json(LIVE)) }
    if (p === '/api/admin/alerts/504') return route.fulfill(json({ success: true, data: SLOW }))
    if (p === '/api/admin/alerts/504/live-context') return route.fulfill(json(LIVE_SLOW))
    return route.fallback()
  })
  await page.route((u) => new URL(u).pathname === '/api/monitoring/http/101/check', (r) => { sink.check++; return r.fulfill(json({ success: true, data: { ok: false } })) })
  await page.route((u) => new URL(u).pathname === '/api/monitoring/maintenance/quick/preview', (r) => { sink.preview++; return r.fulfill(json(PREVIEW)) })
  await page.route((u) => new URL(u).pathname === '/api/monitoring/maintenance/quick', (r) => {
    sink.quick.push(JSON.parse(r.request().postData() || '{}'))
    return r.fulfill(json({ success: true, data: { id: 77 } }))
  })
  return sink
}

for (const vp of GATE_VIEWPORTS) {
  test.describe(`Hızlı müdahale — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('alarm penceresi: Şu an kartı + Şimdi kontrol et + açık alarmlar + arıza sınıfı + Bakıma al', async ({ page }) => {
      test.setTimeout(150_000)
      const sink = await routes(page)
      await page.goto('/?tab=alerthistory')
      // Dar ekranda kart (başlık düğmesi), genişte tablo satırı açar — ikisi de data-alert-open
      const open = page.locator('[data-alert-card][data-alert-id="501"] [data-alert-open], [data-alert-row][data-alert-id="501"]').first()
      await open.waitFor({ timeout: 60_000 })
      await open.click()
      const detail = page.locator('[data-slot="alert-detail"][data-alert-id="501"]')
      const live = detail.locator('[data-slot="alert-live"]')
      await expect(live).toBeVisible({ timeout: 20_000 })
      await expect(live).toHaveAttribute('data-status', 'down')
      await expect(live.locator('[data-slot="alert-live-failure"]')).toContainText('Bağlantı reddedildi')
      await expect(detail.locator('[data-slot="alert-failure-class"]')).toContainText(/İlk adım|First step/)
      await expect(detail.locator('[data-slot="alert-related-item"]')).toHaveCount(2)
      await page.waitForTimeout(400)   // pencere animasyonu
      await expectLayout(page, '[data-slot="alert-detail"]', { touch: vp.touch, label: `alarm ayrıntısı @${vp.name}` })
      await detail.screenshot({ path: `${SHOTS}/alert-live-${vp.name}.png` })

      // Şimdi kontrol et: türün mevcut elle kontrol ucu; ardından bağlam yeniden okunur
      const before = sink.live
      await live.locator('[data-slot="alert-live-check"]').click()
      await expect.poll(() => sink.check).toBe(1)
      await expect.poll(() => sink.live).toBeGreaterThan(before)
      await expect(live.locator('[data-slot="alert-live-result"]')).toHaveAttribute('data-ok', 'true')

      // Bakıma al → menü → 1 sa → onay penceresi (önizleme, etkilenen izlemeler, not) → /quick
      await detail.locator('[data-slot="quick-maintenance-trigger"]').click()
      const menu = page.getByRole('menu')
      await expect(menu).toBeVisible()
      await expectInViewport(menu, vp.width, `bakım menüsü @${vp.name}`)
      if (vp.touch) await expectLayout(page, '[data-slot="quick-maintenance-menu"]', { touch: true, label: `bakım menüsü @${vp.name}` })
      await menu.locator('[data-slot="quick-maintenance-preset"][data-minutes="60"]').click()
      const dlg = page.getByRole('dialog').filter({ has: page.locator('[data-slot="quick-maintenance-start"]') })
      await expect(dlg).toBeVisible()
      await expect(dlg.locator('[data-slot="quick-maintenance-affected-item"]')).toHaveCount(2)
      await expect(dlg.locator('[data-slot="quick-maintenance-hidden"]')).toBeVisible()
      await expect(dlg.locator('[data-slot="quick-maintenance-target"]')).toContainText(LONG_NAME)
      await page.waitForTimeout(400)
      await expectInViewport(dlg, vp.width, `bakım penceresi @${vp.name}`)
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `bakım penceresi @${vp.name}` })
      await dlg.screenshot({ path: `${SHOTS}/quick-maintenance-${vp.name}.png` })
      await dlg.locator('[data-slot="quick-maintenance-note"]').fill('Sürüm geçişi — ödeme arka ucu yeniden başlatılıyor')
      await dlg.locator('[data-slot="quick-maintenance-start"]').click()
      await expect.poll(() => sink.quick.length).toBe(1)
      expect(sink.quick[0]).toMatchObject({ minutes: 60, description: 'Sürüm geçişi — ödeme arka ucu yeniden başlatılıyor',
        targets: [{ type: 'http', target: LONG_URL, name: LONG_NAME }] })
      await expect(dlg).toHaveCount(0)
    })

    test('kesinti olmayan alarm: "Kontrol çalıştı" (asla yeşil sağlıklı değil) + yanıt süresi; taşma yok', async ({ page }) => {
      test.setTimeout(120_000)
      await routes(page)
      await page.goto('/?tab=alerthistory')
      const open = page.locator('[data-alert-card][data-alert-id="504"] [data-alert-open], [data-alert-row][data-alert-id="504"]').first()
      await open.waitFor({ timeout: 60_000 })
      await open.click()
      const detail = page.locator('[data-slot="alert-detail"][data-alert-id="504"]')
      const live = detail.locator('[data-slot="alert-live"]')
      await expect(live).toBeVisible({ timeout: 20_000 })
      await expect(live).toHaveAttribute('data-status', 'ran')
      const badge = live.locator('[data-slot="alert-live-status"]')
      await expect(badge).toHaveText(/Kontrol çalıştı|Check ran/)
      expect(await badge.getAttribute('class')).not.toMatch(/success/)
      await expect(live.locator('[data-slot="alert-live-ran-hint"]')).toBeVisible()
      await expect(live.locator('[data-slot="alert-live-response"]')).toContainText('2481 ms')
      await page.waitForTimeout(400)
      await expectLayout(page, '[data-slot="alert-detail"]', { touch: vp.touch, label: `yavaşlık alarmı @${vp.name}` })
      await live.screenshot({ path: `${SHOTS}/alert-live-ran-${vp.name}.png` })
    })

    test('izleme kartı: Bakıma al ikonu eylem satırında, ızgara taşmaz; ping grafiğinde alarm dönemi + değişiklik', async ({ page }) => {
      test.setTimeout(150_000)
      await routes(page)
      const at = (h) => new Date(Date.now() - h * 3_600_000).toISOString().slice(0, 19)
      await page.route((u) => /^\/api\/monitoring\/ping\/\d+\/response-series$/.test(new URL(u).pathname), (r) => r.fulfill(json({ success: true, data: {
        bucket: 'hour', unit: 'ms', from: at(24), to: at(0), total: 24, down_total: 1, capped: false,
        series: Array.from({ length: 24 }, (_, h) => ({ ts: at(24 - h), avg: 20 + (h % 5), min: 15, max: 40, p95: 35, count: 12, down: h === 20 ? 1 : 0 })),
        alarms: [{ from: at(5), to: at(3), level: 'CRITICAL', type: 'PING_DOWN' }, { from: at(1), to: null, level: 'HIGH', type: 'PING_SLOW' }],
        changes: [{ at: at(6), event: 'UPDATE', fields: ['intervalSeconds', 'slowThresholdMs'] }],
      } })))

      await page.goto('/?tab=http')
      const cards = page.locator('.upt-grid > [data-slot="card"]')
      await expect(cards.first()).toBeVisible({ timeout: 30_000 })
      const triggers = page.locator('.upt-grid [data-slot="quick-maintenance-trigger"]')
      await expect(triggers.first()).toBeVisible()
      await page.waitForTimeout(300)
      await expectLayout(page, '.upt-grid', { touch: vp.touch, label: `HTTP kartları @${vp.name}` })
      await cards.first().screenshot({ path: `${SHOTS}/card-${vp.name}.png` })
      // Tetik kartı açmaz, menüyü açar
      await triggers.first().click()
      await expect(page.getByRole('menu')).toBeVisible()
      await expect(page).not.toHaveURL(/monitor=/)
      await page.keyboard.press('Escape')

      await page.goto('/?tab=ping&monitor=100&mtab=chart')
      const panel = page.locator('[data-slot="chart-panel"]')
      await expect(panel).toBeVisible({ timeout: 30_000 })
      const events = panel.locator('[data-slot="chart-events"]')
      await expect(events.locator('[data-slot="chart-event"][data-kind="alarm"]')).toHaveCount(2)
      await expect(events.locator('[data-slot="chart-event"][data-kind="change"]')).toHaveCount(1)
      await expect(panel.locator('.recharts-reference-area').first()).toBeAttached()
      await expect(panel.locator('.recharts-reference-line').first()).toBeAttached()
      await page.waitForTimeout(300)
      await expectLayout(page, '[data-slot="chart-panel"]', { touch: vp.touch, label: `ping grafiği @${vp.name}` })
      await panel.screenshot({ path: `${SHOTS}/ping-chart-${vp.name}.png` })
    })
  })
}
