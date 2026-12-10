// Gürültü önerisi geri-testi + "uygulandı" bilgisi (R3 Öneri 12 / 8, 2026-12-10): öneri kartında "Geri-test" penceresi
// açılır, aday değer gönderilir, sonuç kutucukları sığar; uzun hedef adı sarılır; eski sunucu (405) ve izleme bulunamadı
// ayrı söylenir. 390 / 768 dokunmatik / 1280.
import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { GATE_VIEWPORTS, expectLayout, json } from './support/gateChecks.js'

const LONG = 'https://cok-uzun-bir-alt-alan-adi.flap-ornegi.example.com/saglik/kontrol/uzun/yol/adi/olan/hedef'
const rows = Array.from({ length: 7 }, () => Array(24).fill(0))
const NOISE = { days: 7, total: 12, critical: 0, distinct_targets: 2, still_open: 0, resolved_pct: 100, resolved_total: 12, mttr_minutes: 3,
  off_hours: 0, off_hours_pct: 0, per_day_avg: 1.7, silenced_total: 0, noisy_targets: 1, flap_targets: 1, flap_alerts: 9, noise_score: 60, night_pct: 0,
  series: [], top: [], flapping: [], heat: { rows, peak: 0, by_hour: [], by_day: [] }, hours: [], by_type: [], teams: [],
  team_options: [{ id: 1, name: 'Takım A' }], my_team_ids: [1], default_team_id: 1,
  suggestions: [
    { code: 'FLAPPING', severity: 'HIGH', title_key: 'noise.sug.FLAPPING', target: LONG, type: 'HTTP_DOWN', monitor_type: 'http',
      team_id: 1, team_name: 'Takım A (Dijital Kanallar / Ödeme Altyapısı Uygulama Geliştirme)', count: 9, params: [9, 3.5],
      action: { kind: 'open_monitor', tab: 'http', params: { q: 'flap' } },
      applied: { at: '2026-12-06T12:00:00', monitor_id: 1, monitor_type: 'http', window_hours: 84, before: 10, after: 4, change_pct: -60, state: 'measured' } },
    { code: 'SLOW_THRESHOLD_TIGHT', severity: 'MEDIUM', title_key: 'noise.sug.SLOW_THRESHOLD_TIGHT', target: 'slow.example.com', type: 'PING_SLOW',
      monitor_type: 'ping', team_id: 1, team_name: 'Takım A', count: 3, params: [3], action: { kind: 'open_monitor', tab: 'ping', params: { q: 'slow' } },
      applied: { at: '2026-12-09T12:00:00', monitor_id: 3, monitor_type: 'ping', window_hours: 20, before: 1, after: 0, change_pct: null, state: 'early' } },
  ] }

const RESULT = { approximate: true, rows: 1200, days: 30, truncated: true, covered_from: '2026-11-20T08:00:00',
  confirm: { episodes: 12, current: { attempts: 3, interval_seconds: 30, wait_seconds: 90, episodes: 12, alarms: 9, uncertain: 2 },
    candidate: { attempts: 6, interval_seconds: 60, wait_seconds: 360, episodes: 12, alarms: 3, uncertain: 0 },
    extra_delay_seconds: 270, missed_short: { count: 6, longest_seconds: 300, uncertain: 0 } },
  slow: { supported: true, current_threshold_ms: 1000, candidate_threshold_ms: 2000, current: { alarms: 4, uncertain: 0 }, candidate: { alarms: 1, uncertain: 1 } } }

for (const vp of GATE_VIEWPORTS) {
  test.describe(`Gürültü geri-testi — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('öneri kartı: uygulandı bilgisi, Geri-test penceresi, aday değer, sığma', async ({ page }) => {
      test.setTimeout(150_000)
      const bodies = []
      await page.addInitScript(() => { try { sessionStorage.setItem('alh-noise-open', 'true') } catch { /* yok */ } })
      await mockApi(page, { role: 'ADMIN', globalAdmin: true, teamIds: [1] })
      await page.route((u) => new URL(u).pathname === '/api/admin/alerts/noise', (r) => r.fulfill(json({ success: true, data: NOISE })))
      await page.route((u) => new URL(u).pathname === '/api/monitoring/noise-backtest', async (r) => {
        const b = JSON.parse(r.request().postData() || '{}')
        bodies.push(b)
        if (b.target === 'slow.example.com') return r.fulfill(json({ success: false, code: 'NOISE_BACKTEST_MONITOR_NOT_FOUND', error: 'x' }, 404))
        return r.fulfill(json({ success: true, data: RESULT }))
      })
      await page.goto('/?tab=alerthistory')
      const card = page.locator('[data-slot="noise-suggestion"][data-code="FLAPPING"]')
      await expect(card).toBeVisible({ timeout: 60_000 })
      await expect(card.locator('[data-slot="noise-applied"]')).toHaveAttribute('data-state', 'measured')
      await expect(card.locator('[data-slot="noise-applied-badge"]')).toContainText(/60/)
      const slowCard = page.locator('[data-slot="noise-suggestion"][data-code="SLOW_THRESHOLD_TIGHT"]')
      await expect(slowCard.locator('[data-slot="noise-applied"]')).toHaveAttribute('data-state', 'early')
      await expect(slowCard.locator('[data-slot="noise-applied-badge"]')).not.toContainText('%')
      await card.scrollIntoViewIfNeeded()
      await expectLayout(page, '[data-slot="noise-suggestion"]', { touch: vp.touch, label: `öneri kartları @${vp.name}` })

      await card.locator('[data-slot="noise-suggestion-backtest"]').click()
      const dlg = page.locator('[data-slot="noise-bt-dialog"]')
      await expect(dlg.locator('[data-slot="noise-bt-results"]')).toBeVisible({ timeout: 20_000 })
      await expect(dlg.locator('[data-slot="noise-bt-approx"]')).toBeVisible()
      await expect(dlg.locator('[data-slot="noise-bt-truncated"]')).toBeVisible()
      expect(bodies[0]).toEqual({ monitor_type: 'http', target: LONG })
      await dlg.locator('[data-slot="noise-bt-attempts"]').fill('6')
      await dlg.locator('[data-slot="noise-bt-interval"]').fill('60')
      await dlg.locator('[data-slot="noise-bt-slow"]').fill('2000')
      // Geliştirme sunucusunda kök StrictMode açılış isteğini iki kez başlatır (ilki iptal edilir); sayıyı tıklamadan önce al.
      const before = bodies.length
      await dlg.locator('[data-slot="noise-bt-run"]').click()
      await expect.poll(() => bodies.length).toBe(before + 1)
      expect(bodies.at(-1)).toEqual({ monitor_type: 'http', target: LONG, confirm_attempts: 6, confirm_interval_seconds: 60, slow_threshold_ms: 2000 })
      await expect(dlg.locator('[data-slot="noise-bt-cand"]')).toHaveAttribute('data-tone', 'better')
      await page.waitForTimeout(400)
      const box = await dlg.boundingBox()
      expect(box.x).toBeGreaterThanOrEqual(-1)
      expect(box.x + box.width).toBeLessThanOrEqual(vp.width + 1)
      await expectLayout(page, '[data-slot="noise-bt-dialog"]', { touch: vp.touch, label: `geri-test penceresi @${vp.name}` })
      await page.keyboard.press('Escape')
      await expect(dlg).toHaveCount(0)

      // Ping: yavaşlık alanı yok; sunucu izlemeyi bulamadı → kendi metni (eski sunucu değil)
      await slowCard.locator('[data-slot="noise-suggestion-backtest"]').click()
      await expect(dlg).toBeVisible()
      await expect(dlg.locator('[data-slot="noise-bt-slow"]')).toHaveCount(0)
      await expect(dlg.locator('[data-slot="empty"]')).toBeVisible({ timeout: 20_000 })
      await expect(dlg.locator('[data-slot="noise-bt-results"]')).toHaveCount(0)
    })

    test('eski sunucu (405): "bu sürümde yok", sonuç kutusu çizilmez', async ({ page }) => {
      test.setTimeout(120_000)
      await page.addInitScript(() => { try { sessionStorage.setItem('alh-noise-open', 'true') } catch { /* yok */ } })
      await mockApi(page, { role: 'ADMIN', globalAdmin: true, teamIds: [1] })
      await page.route((u) => new URL(u).pathname === '/api/admin/alerts/noise', (r) => r.fulfill(json({ success: true, data: NOISE })))
      await page.route((u) => new URL(u).pathname === '/api/monitoring/noise-backtest', (r) => r.fulfill(json({ success: false, code: 'METHOD_NOT_ALLOWED' }, 405)))
      await page.goto('/?tab=alerthistory')
      const card = page.locator('[data-slot="noise-suggestion"][data-code="FLAPPING"]')
      await expect(card).toBeVisible({ timeout: 60_000 })
      await card.locator('[data-slot="noise-suggestion-backtest"]').click()
      const dlg = page.locator('[data-slot="noise-bt-dialog"]')
      await expect(dlg.locator('[data-slot="empty"][data-tone="neutral"]')).toBeVisible({ timeout: 20_000 })
      await expect(dlg.locator('[data-slot="noise-bt-results"]')).toHaveCount(0)
    })
  })
}
