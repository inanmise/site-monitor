// Değişiklik etkisi (R3 öneri 8, 2026-12-10) — gerçek tarayıcıda: HTTP izlemesinin Değişiklikler sekmesinde bir güncelleme
// satırı açılınca "Etki" bölümü bir kez okunur; alarm / erişilebilirlik / yanıt kutucukları önce → sonra değeri gösterir,
// "henüz erken" durumu sayı uydurmaz. Telefon (390, dokunmatik), tablet (768, dokunmatik), dizüstü (1280): taşma yok,
// metin kesilmez, dokunma hedefleri ≥ 40 px.
import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { GATE_VIEWPORTS, expectLayout } from './support/gateChecks.js'

for (const vp of GATE_VIEWPORTS) {
  test.describe(`Değişiklik etkisi — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('güncelleme satırı açılınca etki bir kez okunur; kutucuklar sığar', async ({ page }) => {
      test.setTimeout(120_000)
      const calls = []
      page.on('request', (r) => { const u = new URL(r.url()); if (u.pathname.startsWith('/api/') && u.pathname.endsWith('/impact')) calls.push(u.pathname) })
      await mockApi(page, { role: 'ADMIN', globalAdmin: true, teamIds: [1] })
      await page.goto('/?tab=http&monitor=100&mtab=changes')
      const tab = page.locator('[data-slot="change-history"]')
      await expect(tab).toBeVisible({ timeout: 20_000 })
      expect(calls, 'liste satırı başına istek yok').toEqual([])
      // seq 1 = UPDATE (aralık 300 → 60)
      const row = tab.locator('[data-chg-row="1"] [data-open-detail], [data-chg-row="1"][data-open-detail]').first()
      await row.click()
      const impact = page.locator('[data-slot="chg-impact"]')
      await expect(impact).toHaveAttribute('data-state', 'measured', { timeout: 10_000 })
      await expect(impact.locator('[data-slot="chg-impact-tile"]')).toHaveCount(3)
      await expect(impact.locator('[data-kind="alarms"]')).toHaveAttribute('data-tone', 'better')
      await expect(impact.locator('[data-kind="availability"]')).toContainText('99')
      expect(calls).toEqual(['/api/monitoring/changes/http/100/1/impact'])
      await expectLayout(page, '[data-slot="change-history"]', { touch: vp.touch, label: 'değişiklik etkisi' })
    })

    test('henüz erken: sayı yok, açıklama sarılır', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page, { role: 'ADMIN', globalAdmin: true, teamIds: [1],
        changeImpact: { state: 'early', window_hours: 3, min_hours: 24, measurable_at: '2026-12-11T09:00:00Z' } })
      await page.goto('/?tab=http&monitor=100&mtab=changes')
      const tab = page.locator('[data-slot="change-history"]')
      await expect(tab).toBeVisible({ timeout: 20_000 })
      await tab.locator('[data-chg-row="3"] [data-open-detail], [data-chg-row="3"][data-open-detail]').first().click()
      const impact = page.locator('[data-slot="chg-impact"]')
      await expect(impact).toHaveAttribute('data-state', 'early', { timeout: 10_000 })
      await expect(impact.locator('[data-slot="chg-impact-tile"]')).toHaveCount(0)
      await expectLayout(page, '[data-slot="change-history"]', { touch: vp.touch, label: 'henüz erken' })
    })
  })
}
