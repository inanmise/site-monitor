import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { PERMS, mockCertApi } from './support/certMocks.js'
import { GATE_VIEWPORTS, expectLayout, json } from './support/gateChecks.js'

// 2026-12-25 (kullanıcı: "Sertifika Panosu sayfasındaki veya diğer sayfalardaki istatistikler alanını daha da görünür hale
// getirelim. sizin için bugün alanını da yine daha iyi görünür yapalım."):
//   - İstatistikler şeridi kapalıyken başlıkta tonlu özet çipleri (sarar, kesilmez); Sertifika Panosu'nda şerit varsayılan
//     AÇIK, seçim kişi başına hatırlanır (`sm.stats.open.<sayfa>`); izleme sayfasında kapalı başlar, açılınca hatırlanır.
//   - "Sizin için — bugün" konu varken AÇIK başlar; başlıkta en kötü tonda sayı rozeti, kapalıyken kart başına çip.
// Ölçü: 390 / 768 (gerçek dokunmatik) / 1280 — taşma yok, metin kesilmez, dokunmatikte hedefler ≥ 40 px; ekran görüntüleri
// testin SONUNDA (fullPage dokunmatik öykünmesini sıfırlar).
const SHOTS = process.env.SV_SHOTS_DIR || 'test-results/stats-visibility'
const LONG_DOMAIN = 'odeme-servisleri-yedek-bolge-2.cok-uzun-bir-alt-alan-adi.example.com'
const STATS = { total_certificates: 128, valid: 97, warning_count: 18, critical_count: 7, expired: 3, error: 2, monitored_domains: 128 }
const EMPTY_MON = { flapping: { count: 0, items: [] }, slow: { count: 0, items: [] }, stale: { count: 0, paused: 0, items: [] },
  domains: { count: 0, expired: 0, items: [] }, notifications: { count: 0, email: 0, webhook: 0, push: 0, items: [] },
  health: { count: 0, critical: 0, items: [] } }
const TODAY = {
  certs: { count: 3, expired: 1, items: [{ domain: LONG_DOMAIN, days: -2 }, { domain: 'www.example.com', days: 4 }] },
  alerts: { count: 2, critical: 1, items: [{ id: 1, domain: 'api.example.com', type: 'HTTP_DOWN', level: 'CRITICAL', created_at: '2026-12-25T07:00:00' }] },
  ...EMPTY_MON,
  slow: { count: 1, items: [{ type: 'http', id: 101, name: 'Kurumsal Web Sitesi — Ana Sayfa (Bireysel Bankacılık Giriş)', ms: 2400 }] },
  weekly: { count: 0, missing: 0, items: [] },
}

async function mockAll(page) {
  await mockApi(page, { perms: { ...PERMS, 'alerts.read': { view: true }, 'monitoring.read': { view: true } } })
  await mockCertApi(page)
  await page.route((u) => new URL(u).pathname === '/api/stats', (r) => r.fulfill(json({ success: true, data: STATS })))
  await page.route((u) => new URL(u).pathname === '/api/me/today', (r) => r.fulfill(json({ success: true, data: TODAY })))
}

const chipKeys = (root) => root.locator('[data-slot="stats-chip"]').evaluateAll((els) => els.map((e) => e.getAttribute('data-key')))

for (const vp of GATE_VIEWPORTS) {
  test.describe(`istatistik + bugün görünürlüğü (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('Sertifika Panosu: şerit açık başlar, kapanınca çipler, seçim hatırlanır; bugün rozeti + çipler', async ({ page }) => {
      test.setTimeout(120_000)
      await mockAll(page)
      await page.goto('/?tab=dashboard')

      // "Sizin için — bugün": konu var → açık; rozet en kötü ton (süresi dolmuş sertifika + kritik alarm → danger)
      const todayHead = page.locator('[data-slot="today-head"]')
      await expect(todayHead).toBeVisible({ timeout: 20_000 })
      await expect(todayHead).toHaveAttribute('aria-expanded', 'true')
      const badge = page.locator('[data-slot="today-badge"]')
      await expect(badge).toHaveAttribute('data-tone', 'danger')
      await expect(badge).toHaveText('6')

      // İstatistikler şeridi varsayılan AÇIK (Sertifika Panosu)
      const statsBox = page.locator('[data-tour="dash-stats"]')
      const statsToggle = statsBox.locator('[data-slot="stats-toggle"]')
      await expect(statsToggle).toHaveAttribute('aria-expanded', 'true')
      // Özet çipleri tetiğin İÇİNDE (aynı kutuda "Sizin için — bugün" paneli de var → tetikle sınırla)
      await expect(statsToggle.locator('[data-slot="stats-toggle-summary"]')).toHaveCount(0)
      await expectLayout(page, '[data-tour="dash-stats"], section.today', { touch: vp.touch, label: `${vp.name} açık` })
      if (vp.touch) {
        expect((await statsToggle.boundingBox()).height).toBeGreaterThanOrEqual(44)
        expect((await todayHead.boundingBox()).height).toBeGreaterThanOrEqual(44)
      }

      // Kapat → başlıkta tonlu çipler (toplam / kritik / uyarı / süresi dolmuş), seçim saklanır
      await statsToggle.click()
      await expect(statsToggle).toHaveAttribute('aria-expanded', 'false')
      const summary = statsToggle.locator('[data-slot="stats-toggle-summary"]')
      await expect(summary).toBeVisible()
      expect(await chipKeys(summary)).toEqual(['total', 'critical', 'warning', 'expired'])
      await expect(summary.locator('[data-key="critical"]')).toHaveAttribute('data-tone', 'danger')
      await expect(summary.locator('[data-key="total"]')).toHaveAttribute('data-tone', 'neutral')
      expect(await page.evaluate(() => localStorage.getItem('sm.stats.open.dashboard'))).toBe('false')

      // Bugün panelini kapat → kart başına çip (sertifika / alarm / yavaş)
      await todayHead.click()
      await expect(todayHead).toHaveAttribute('aria-expanded', 'false')
      const todayChips = todayHead.locator('[data-slot="stats-toggle-summary"]')
      await expect(todayChips).toBeVisible()
      expect(await chipKeys(todayChips)).toEqual(['certs', 'alerts', 'slow'])
      await expectLayout(page, '[data-tour="dash-stats"], section.today', { touch: vp.touch, label: `${vp.name} kapalı` })

      // Çipler başlığın içinde kalır (sarar, taşmaz)
      const headBox = await statsToggle.boundingBox()
      const sumBox = await summary.boundingBox()
      expect(sumBox.x + sumBox.width).toBeLessThanOrEqual(headBox.x + headBox.width + 1)
      expect(sumBox.y + sumBox.height).toBeLessThanOrEqual(headBox.y + headBox.height + 1)

      // Yeniden yükle → iki seçim de hatırlanır (kapalı)
      await page.reload()
      await expect(page.locator('[data-tour="dash-stats"] [data-slot="stats-toggle"]')).toHaveAttribute('aria-expanded', 'false', { timeout: 20_000 })
      await expect(page.locator('[data-slot="today-head"]')).toHaveAttribute('aria-expanded', 'false')
      await page.screenshot({ path: `${SHOTS}/dashboard-closed-${vp.width}.png`, fullPage: false })

      // Açık hâlin görüntüsü (en sonda — fullPage dokunmatik öykünmesini sıfırlar)
      await page.locator('[data-tour="dash-stats"] [data-slot="stats-toggle"]').click()
      await page.locator('[data-slot="today-head"]').click()
      await expect(page.locator('[data-slot="today-grid"]')).toBeVisible()
      await page.screenshot({ path: `${SHOTS}/dashboard-open-${vp.width}.png`, fullPage: true })
    })

    test('izleme sayfası (HTTP): kapalı başlar, çipler; açılınca hatırlanır; stat= süzgeci açık tutar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockAll(page)
      await page.goto('/?tab=http')
      const toggle = page.locator('[data-slot="stats-toggle"]').first()
      await expect(toggle).toBeVisible({ timeout: 20_000 })
      await expect(toggle).toHaveAttribute('aria-expanded', 'false')
      const summary = page.locator('[data-slot="stats-toggle-summary"]').first()
      await expect(summary).toBeVisible()
      const keys = await chipKeys(summary)
      expect(keys[0]).toBe('total')
      expect(keys.length).toBeGreaterThan(1)
      await expectLayout(page, '[data-slot="stats-toggle"]', { touch: vp.touch, label: `${vp.name} http kapalı` })
      if (vp.touch) expect((await toggle.boundingBox()).height).toBeGreaterThanOrEqual(44)
      await page.screenshot({ path: `${SHOTS}/http-closed-${vp.width}.png`, fullPage: false })

      // Aç → hatırlanır; yeniden yüklemede açık gelir
      await toggle.click()
      await expect(toggle).toHaveAttribute('aria-expanded', 'true')
      expect(await page.evaluate(() => localStorage.getItem('sm.stats.open.http'))).toBe('true')
      await page.reload()
      await expect(page.locator('[data-slot="stats-toggle"]').first()).toHaveAttribute('aria-expanded', 'true', { timeout: 20_000 })

      // Saklı seçim "kapalı" olsa da stat= süzgeci şeridi açık tutar
      await page.evaluate(() => localStorage.setItem('sm.stats.open.http', 'false'))
      await page.goto('/?tab=http&stat=down')
      await expect(page.locator('[data-slot="stats-toggle"]').first()).toHaveAttribute('aria-expanded', 'true', { timeout: 20_000 })
      await expectLayout(page, '[data-slot="stats-toggle"]', { touch: vp.touch, label: `${vp.name} http açık` })
      await page.screenshot({ path: `${SHOTS}/http-open-${vp.width}.png`, fullPage: true })
    })
  })
}
