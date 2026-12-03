// Gürültü ve ulaşma paketi İ2 (2026-12-03) — gerçek tarayıcıda 390 (dokunmatik) / 768 (dokunmatik) / 1280:
//   - süreli duraklatma (§7): kart eylem satırında kum saati menüsü → "1 saat" → pencere (hedef adı tam, neden) →
//     POST /api/monitoring/pause-plans/http/100 {minutes: 60, reason}; duraklatılmış kartta "Otomatik devam" notu ve
//     menüde mevcut plan + planı kaldır (onay → DELETE);
//   - bakım sonu doğrulaması (§10): formda "Bitişte doğrula" kutusu → gövdede verifyAtEnd; "Tüm izlemeler"de kilitli;
//     listede son doğrulamanın notu (ham kod yok);
//   - titreşim rozeti (§14): Alarm Geçmişi satırında ve ayrıntıda.
// Her ekranda: taşma yok, metin kesilmez, dokunma hedefleri ≥ 40 px. API mock'lu — hiçbir şey gerçekte duraklatılmaz.
import { test, expect } from '@playwright/test'
import { mockApi, MONITORS } from './support/monitorMocks.js'
import { GATE_VIEWPORTS, expectLayout, expectInViewport, json } from './support/gateChecks.js'

const SHOTS = 'C:/Users/7636/AppData/Local/Temp/claude/09fb01d3644bf6b9/3072f190-74bf-4967-b357-7222e84097a2/scratchpad/i2-shots'
const ahead = (h) => new Date(Date.now() + h * 3_600_000).toISOString().slice(0, 19)
const ago = (ms) => new Date(Date.now() - ms).toISOString().slice(0, 19)
const LONG_TEAM = 'Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi (Teknoloji / Kanal Yönetimi)'
const LONG_REASON = 'Ödeme arka ucu sürüm geçişi — veritabanı şema güncellemesi ve önbellek ısıtması tamamlanana dek'

const PERMS = {
  success: true,
  data: {
    'maintenance.manage': { view: true, edit: true }, 'maintenance.view': { view: true },
    'alerts.read': { view: true }, 'alerts.actions': { execute: true },
    'monitoring.read': { view: true }, 'monitoring.trigger': { execute: true }, 'monitoring.crud': { view: true, edit: true },
  },
  scope: { global_admin: true, monitoring_all: true, noc_operator: false, noc_console: false },
}

// Duraklatılmış HTTP izlemesi (senaryo 2 — uzun alan adı) için plan
const PAUSED = MONITORS.http[2]
const ACTIVE = MONITORS.http[0]
const PLAN = { monitor_type: 'http', monitor_id: PAUSED.id, resume_at: ahead(26), reason: LONG_REASON, paused_by: 'Ayşegül Nur Karaosmanoğlu-Yıldırımtekin', state: 'PLANNED' }

async function routes(page) {
  const sink = { schedules: [], cancels: [], posts: [], planReads: 0 }
  await mockApi(page, { role: 'ADMIN', globalAdmin: true, teamIds: [1] })
  await page.route((u) => new URL(u).pathname === '/api/me/permissions', (r) => r.fulfill(json(PERMS)))
  await page.route((u) => new URL(u).pathname.startsWith('/api/monitoring/pause-plans'), async (route) => {
    const req = route.request()
    const p = new URL(req.url()).pathname
    const m = req.method()
    let mt
    if (p === '/api/monitoring/pause-plans' && m === 'GET') { sink.planReads++; return route.fulfill(json({ success: true, data: { items: [PLAN] } })) }
    if ((mt = p.match(/^\/api\/monitoring\/pause-plans\/([a-z]+)\/(\d+)$/))) {
      if (m === 'POST') {
        const body = JSON.parse(req.postData() || '{}')
        sink.schedules.push({ type: mt[1], id: Number(mt[2]), body })
        return route.fulfill(json({ success: true, data: { active: false, resume_at: ahead(1) } }))
      }
      if (m === 'DELETE') { sink.cancels.push({ type: mt[1], id: Number(mt[2]) }); return route.fulfill(json({ success: true })) }
    }
    return route.fallback()
  })
  return sink
}

const WINDOWS = [
  { id: 1, name: 'Ödeme altyapısı gece yama penceresi (Kurumsal ve Bireysel Bankacılık Uçları)', description: null,
    all_monitors: false, targets: [{ type: 'http', target: MONITORS.http[0].url, name: MONITORS.http[0].name }], target_count: 1,
    recurrence: 'NONE', start_at: ago(4 * 3_600_000), timezone: 'Europe/Istanbul', duration_minutes: 90, status: 'completed', team_id: 1,
    created_by: 'demo', verify_at_end: true,
    last_verify: { state: 'SENT', occurrence_end: ago(2.5 * 3_600_000), finished_at: ago(2.4 * 3_600_000),
      counts: { total: 3, healthy: 2, failing: 1, unchecked: 0, open_alarms: 1 } } },
  { id: 2, name: 'Haftalık ağ bakımı', description: null, all_monitors: false,
    targets: [{ type: 'http', target: MONITORS.http[1].url, name: MONITORS.http[1].name }], target_count: 1, recurrence: 'WEEKLY',
    days_of_week: '2,4', start_at: ago(200 * 3_600_000), timezone: 'Europe/Istanbul', duration_minutes: 60, status: 'upcoming', team_id: 1,
    created_by: 'demo', next_occurrence: ahead(40), verify_at_end: true, last_verify_error: true },
]

async function mockMaintenance(page) {
  const sink = { posts: [] }
  await page.route((u) => new URL(u).pathname.startsWith('/api/monitoring/maintenance'), async (route) => {
    const req = route.request()
    const p = new URL(req.url()).pathname
    if (p === '/api/monitoring/maintenance' && req.method() === 'GET') return route.fulfill(json({ success: true, data: WINDOWS }))
    if (p === '/api/monitoring/maintenance' && req.method() === 'POST') {
      sink.posts.push(JSON.parse(req.postData() || '{}'))
      return route.fulfill(json({ success: true, data: { id: 99 } }))
    }
    if (p === '/api/monitoring/maintenance/active') return route.fulfill(json({ success: true, data: [] }))
    return route.fallback()
  })
  return sink
}

const FLAPPY = [
  { id: 601, domain: 'https://odeme-servisleri-yedek-bolge-2.cok-uzun-bir-alt-alan-adi.example.com/', alert_type: 'HTTP_DOWN',
    alert_level: 'HIGH', resolved: false, acknowledged: false, created_at: ago(10 * 60_000), team_id: 1, team_name: LONG_TEAM,
    act_scope: true, notify_scope: true, message: 'HTTP 503 — yük dengeleyici arka uç havuzu boş', flap_brake: 'SUPPRESSED' },
  { id: 602, domain: 'https://api.example.com/', alert_type: 'HTTP_DOWN', alert_level: 'HIGH', resolved: false, acknowledged: false,
    created_at: ago(40 * 60_000), team_id: 1, team_name: LONG_TEAM, act_scope: true, notify_scope: true,
    message: 'HTTP 502 — ağ geçidi hatası', flap_brake: 'NOTICE' },
]

async function mockAlerts(page) {
  await page.route((u) => new URL(u).pathname.startsWith('/api/admin/alerts'), async (route) => {
    const p = new URL(route.request().url()).pathname
    if (p === '/api/admin/alerts') {
      return route.fulfill(json({ success: true, data: FLAPPY, total: 2, type_counts: { HTTP_DOWN: 2 }, level_counts: { HIGH: 2 },
        unacked_total: 2, stale_total: 0, stale_hours: 24, can_act: true, noc_can_write: false }))
    }
    const mt = p.match(/^\/api\/admin\/alerts\/(\d+)$/)
    if (mt) return route.fulfill(json({ success: true, data: FLAPPY.find((a) => a.id === Number(mt[1])) }))
    return route.fallback()
  })
}

/** Kart: başlıktaki ad ile bulunur (mock adları benzersiz). */
const cardOf = (page, m) => page.locator('.upt-grid > [data-slot="card"]').filter({ hasText: m.name }).first()

for (const vp of GATE_VIEWPORTS) {
  test.describe(`Gürültü ve ulaşma (İ2) — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('süreli duraklatma: menü → 1 saat → pencere → POST; duraklatılmış kartta not + planı kaldır', async ({ page }) => {
      test.setTimeout(150_000)
      const sink = await routes(page)
      await page.goto('/?tab=http')
      const active = cardOf(page, ACTIVE)
      await expect(active).toBeVisible({ timeout: 60_000 })

      // Duraklatılmış kart: "Otomatik devam" notu (plan okunur — tür başına TEK okuma)
      const paused = cardOf(page, PAUSED)
      const note = paused.locator('[data-slot="monitor-pause-plan"]')
      await expect(note).toBeVisible({ timeout: 20_000 })
      await expect(note).toHaveAttribute('data-state', 'planned')
      await expect(note).toContainText(/Resumes automatically|Otomatik devam/)
      await expect(active.locator('[data-slot="monitor-pause-plan"]')).toHaveCount(0)
      expect(sink.planReads).toBe(1)
      await page.waitForTimeout(300)
      await expectLayout(page, '.upt-grid', { touch: vp.touch, label: `HTTP kartları @${vp.name}` })
      await paused.screenshot({ path: `${SHOTS}/paused-card-${vp.name}.png` })

      // Etkin kart: kum saati menüsü → "1 saat" → pencere; tetik kartı açmaz
      await active.locator('[data-slot="timed-pause-trigger"]').click()
      const menu = page.locator('[data-slot="timed-pause-menu"]')
      await expect(menu).toBeVisible()
      await expect(page).not.toHaveURL(/monitor=/)
      await expectInViewport(menu, vp.width, `duraklatma menüsü @${vp.name}`)
      if (vp.touch) await expectLayout(page, '[data-slot="timed-pause-menu"]', { touch: true, label: `duraklatma menüsü @${vp.name}` })
      await expect(menu.locator('[data-slot="timed-pause-option"]')).toHaveCount(5)
      await menu.locator('[data-slot="timed-pause-option"][data-mode="1h"]').click()
      const dlg = page.getByRole('dialog').filter({ has: page.locator('[data-slot="timed-pause-submit"]') })
      await expect(dlg).toBeVisible()
      await expect(dlg.locator('[data-slot="timed-pause-target"]')).toContainText(ACTIVE.name)
      await expect(dlg.locator('[data-slot="timed-pause-modes"] [data-mode="1h"]')).toHaveAttribute('data-state', 'on')
      await dlg.locator('[data-slot="timed-pause-reason"]').fill(LONG_REASON)
      await page.waitForTimeout(400)   // pencere animasyonu
      await expectInViewport(dlg, vp.width, `duraklatma penceresi @${vp.name}`)
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `duraklatma penceresi @${vp.name}` })
      await dlg.screenshot({ path: `${SHOTS}/pause-dialog-${vp.name}.png` })

      // "Tarihe kadar": takvim alanı görünür, sığar
      await dlg.locator('[data-slot="timed-pause-modes"] [data-mode="date"]').click()
      await expect(dlg.locator('[data-slot="timed-pause-date"]')).toBeVisible()
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `duraklatma tarih @${vp.name}` })
      await dlg.locator('[data-slot="timed-pause-modes"] [data-mode="1h"]').click()

      await dlg.locator('[data-slot="timed-pause-submit"]').click()
      await expect.poll(() => sink.schedules.length).toBe(1)
      expect(sink.schedules[0]).toEqual({ type: 'http', id: ACTIVE.id, body: { minutes: 60, reason: LONG_REASON } })
      await expect(dlg).toHaveCount(0)
      // Değişiklik duyurusu planları yeniden okutur
      await expect.poll(() => sink.planReads).toBeGreaterThan(1)

      // Duraklatılmış kartın menüsü: mevcut plan + planı kaldır (onay → DELETE)
      await expect(page.locator('[data-slot="timed-pause-menu"]')).toHaveCount(0)
      await paused.locator('[data-slot="timed-pause-trigger"]').click()
      const pmenu = page.locator('[data-slot="timed-pause-menu"]')
      await expect(pmenu).toBeVisible()
      await expect(pmenu.locator('[data-slot="timed-pause-option"]')).toHaveCount(4)   // süresiz yok
      await expect(pmenu.locator('[data-slot="timed-pause-current"]')).toBeVisible()
      await expectInViewport(pmenu, vp.width, `plan menüsü @${vp.name}`)
      if (vp.touch) await expectLayout(page, '[data-slot="timed-pause-menu"]', { touch: true, label: `plan menüsü @${vp.name}` })
      await pmenu.locator('[data-slot="timed-pause-remove"]').click()
      const confirm = page.getByRole('dialog').filter({ hasText: PAUSED.name })
      await expect(confirm).toBeVisible()
      await expectInViewport(confirm, vp.width, `plan kaldırma onayı @${vp.name}`)
      expect(sink.cancels).toHaveLength(0)
      await confirm.getByRole('button', { name: /^(Remove resume plan|Devam planını kaldır)$/ }).click()
      await expect.poll(() => sink.cancels).toEqual([{ type: 'http', id: PAUSED.id }])
    })

    test('ayrıntı penceresi: başlıkta süreli duraklatma düğmesi ve plan notu', async ({ page }) => {
      test.setTimeout(120_000)
      await routes(page)
      await page.goto(`/?tab=http&monitor=${PAUSED.id}`)
      const header = page.locator('[role="dialog"]').filter({ has: page.locator('[data-slot="timed-pause-trigger"]') }).first()
      await expect(header).toBeVisible({ timeout: 60_000 })
      await expect(header.locator('[data-slot="monitor-pause-plan"]')).toBeVisible({ timeout: 20_000 })
      await page.waitForTimeout(400)
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `ayrıntı başlığı @${vp.name}` })
    })

    test('bakım: "Bitişte doğrula" gövdeye girer, "Tüm izlemeler"de kilitli; listede son doğrulama notu', async ({ page }) => {
      test.setTimeout(150_000)
      await routes(page)
      const sink = await mockMaintenance(page)
      await page.goto('/?tab=maintenance')
      const list = page.locator('[data-slot="mw-list"]')
      await expect(list.locator('[data-id="1"]')).toBeVisible({ timeout: 60_000 })

      const done = list.locator('[data-id="1"] [data-slot="mw-verify"]').first()
      await expect(done).toBeVisible()
      await expect(done).toHaveAttribute('data-kind', 'done')
      await expect(done).toHaveAttribute('data-tone', 'warning')
      await expect(done).not.toContainText(/SENT|mw\.verify/)
      const err = list.locator('[data-id="2"] [data-slot="mw-verify"]').first()
      await expect(err).toHaveAttribute('data-kind', 'error')
      await expect(err).not.toHaveAttribute('data-tone', 'success')
      await page.waitForTimeout(300)
      await expectLayout(page, '[data-slot="maintenance-page"]', { touch: vp.touch, label: `bakım listesi @${vp.name}` })

      await page.getByRole('button', { name: 'New window', exact: true }).first().click()
      const dlg = page.getByRole('dialog', { name: 'New Maintenance Window' })
      await expect(dlg).toBeVisible()
      const opt = dlg.locator('[data-slot="mw-verify-at-end"]')
      const box = opt.getByRole('checkbox')
      await expect(box).not.toBeChecked()
      await dlg.getByRole('textbox', { name: /^Name/ }).fill('Ödeme API sürüm geçişi')
      await dlg.getByRole('tab', { name: /HTTP/ }).click()
      await dlg.locator('[data-slot="mtp-item"]').filter({ hasText: MONITORS.http[2].name }).click()
      await box.click()
      await expect(box).toBeChecked()
      await opt.scrollIntoViewIfNeeded()
      await page.waitForTimeout(300)
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `bakım formu doğrulama @${vp.name}` })
      await opt.screenshot({ path: `${SHOTS}/verify-option-${vp.name}.png` })

      // Başlangıç: takvimden ileri bir gün + saat
      await dlg.locator('[data-slot="date-picker-trigger"]').first().click()
      const cal = page.locator('[data-slot="calendar"]').last()
      await expect(cal).toBeVisible()
      await cal.locator('[data-slot="calendar-nav-button"]').last().click()
      await cal.locator('button[data-day]:not([disabled])').nth(10).click()
      await page.locator('input[type="time"]').last().fill('22:00')
      await page.getByRole('button', { name: 'Done', exact: true }).last().click()
      await dlg.getByRole('button', { name: 'Save', exact: true }).click()
      await expect.poll(() => sink.posts.length, { timeout: 15_000 }).toBe(1)
      expect(sink.posts[0]).toMatchObject({ allMonitors: false, verifyAtEnd: true })

      // "Tüm izlemeler": doğrulama kilitli (sunucu da reddeder)
      await page.getByRole('button', { name: 'New window', exact: true }).first().click()
      const dlg2 = page.getByRole('dialog', { name: 'New Maintenance Window' })
      await expect(dlg2).toBeVisible()
      await dlg2.getByRole('checkbox', { name: 'All monitors (cover everything)' }).click()
      await expect(dlg2.locator('[data-slot="mw-verify-at-end"]').getByRole('checkbox')).toBeDisabled()
    })

    test('Alarm Geçmişi: titreşim rozeti satırda ve ayrıntıda, kesilmeden', async ({ page }) => {
      test.setTimeout(150_000)
      await routes(page)
      await mockAlerts(page)
      await page.goto('/?tab=alerthistory')
      const row = page.locator('[data-alert-card][data-alert-id="601"], [data-alert-row][data-alert-id="601"]').first()
      await row.waitFor({ timeout: 60_000 })
      const badge = row.locator('[data-slot="alert-flap"]')
      await expect(badge).toHaveAttribute('data-flap', 'SUPPRESSED')
      await expect(page.locator('[data-alert-card][data-alert-id="602"] [data-slot="alert-flap"], [data-alert-row][data-alert-id="602"] [data-slot="alert-flap"]').first())
        .toHaveAttribute('data-flap', 'NOTICE')
      await page.waitForTimeout(300)
      // Kartın alan adı satırı bilinçli `line-clamp-2` (İ2'den önceki tasarım; tam adres ayrıntıda) — bu kapının konusu rozet
      await expectLayout(page, '[data-alert-card], [data-alert-row]', { touch: vp.touch, label: `alarm satırları @${vp.name}`,
        allowClip: [/^span\[\] "https:\/\/odeme-servisleri/] })
      await row.screenshot({ path: `${SHOTS}/flap-row-${vp.name}.png` })

      const open = page.locator('[data-alert-card][data-alert-id="601"] [data-alert-open], [data-alert-row][data-alert-id="601"]').first()
      await open.click()
      const detail = page.locator('[data-slot="alert-detail"][data-alert-id="601"]')
      await expect(detail).toBeVisible({ timeout: 20_000 })
      await expect(detail.locator('[data-slot="alert-flap"]').first()).toHaveAttribute('data-flap', 'SUPPRESSED')
      await page.waitForTimeout(400)
      await expectLayout(page, '[data-slot="alert-detail"]', { touch: vp.touch, label: `alarm ayrıntısı @${vp.name}` })
    })
  })
}
