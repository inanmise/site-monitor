import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, mockPqcF2, pqcOverviewF2, PQC_LONG_DOMAIN, PQC_PLAN_NOTE_LONG, PQC_TEAM_LONG } from './support/pqcMocks.js'

// 2026-12-12 (kuantum geçişi paket F2 — plan): Kuantum Geçişi sayfasında eylem listesindeki MEVCUT yenileme planı (kural
// günü sonrası plan uyarısı, "Planla" → mevcut yenileme planı penceresi → aynı plan ucu), takım hazırlık puanı sütunu +
// eğilim penceresi (takım serisi, hedef çizgisi) ve "ne olursa" simülasyonu (salt okuma). Telefon 390 ve tablet 768
// GERÇEK dokunmatik, masaüstü 1280: yatay taşma yok, kırpılan metin yok, dokunma hedefleri ≥ 40 px.
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]

async function noPageOverflow(page) {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
  expect(overflow, 'yatay taşma').toBeLessThanOrEqual(1)
}

/** Kırpılmış metin: kutusundan taşan yaprak öğe (ekran okuyucu metni hariç). */
async function clipped(locator) {
  return locator.evaluate((root) => [...root.querySelectorAll('*')]
    .filter((el) => !el.closest('.sr-only') && el.children.length === 0 && el.textContent.trim())
    .filter((el) => el.scrollWidth - el.clientWidth > 1)
    .map((el) => el.textContent.trim().slice(0, 60)))
}

/** Görünür düğme / radyo / onay kutusu ≥ 40 px (dokunmatik). Onay kutusu ve radyo etiketiyle birlikte tıklanır → etiket satırı ölçülür. */
async function smallTargets(locator) {
  return locator.evaluate((r) => [...r.querySelectorAll('button, [role="tab"]')]
    .filter((b) => b.offsetParent !== null)
    .filter((b) => !['checkbox', 'radio'].includes(b.getAttribute('role')))
    .map((b) => ({ t: (b.getAttribute('aria-label') || b.textContent || '').trim().slice(0, 40), h: b.getBoundingClientRect().height, w: b.getBoundingClientRect().width }))
    .filter((x) => x.h < 39 || x.w < 39))
}

for (const vp of VIEWPORTS) {
  test.describe(`kuantum geçişi plan (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('plan satırları, plan kaydı, takım puanı + eğilim, simülasyon', async ({ page }) => {
      test.setTimeout(150_000)
      const planCalls = []
      const simCalls = []
      await mockApi(page)
      await mockPqc(page, { data: pqcOverviewF2() })
      await mockPqcF2(page, { planCalls, simCalls })
      await page.goto('/?tab=quantum')
      await expect(page.locator('[data-slot="pqp-page"][data-state="ok"]')).toBeVisible({ timeout: 20_000 })

      // ── Eylem listesi: mevcut plan, kural günü sonrası uyarı, not tam görünür ──
      const actions = page.locator('[data-slot="pqp-actions"]')
      const plans = actions.locator('[data-slot="pqc-plan"]')
      await expect(plans).toHaveCount(2)
      await expect(plans.nth(0)).toHaveAttribute('data-late', 'true')
      await expect(plans.nth(0).locator('[data-slot="pqc-plan-late"]')).toBeVisible()
      await expect(plans.nth(0).locator('[data-slot="pqc-plan-note"]')).toHaveText(PQC_PLAN_NOTE_LONG)
      await expect(actions.locator('[data-slot="pqp-plan-summary"]')).toHaveAttribute('data-late', 'true')
      await noPageOverflow(page)
      expect(await clipped(actions), 'eylem listesinde kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(actions), 'eylem listesi dokunma hedefleri').toEqual([])

      // ── "Planla" → mevcut yenileme planı penceresi → aynı plan ucu; satır anında güncellenir ──
      await plans.nth(1).locator('[data-slot="pqc-plan-open"]').click()
      await expect(page.locator('[data-slot="renewal-plan"]')).toBeVisible({ timeout: 20_000 })
      await page.locator('[data-slot="plan-quick"] [data-pick]').first().click()
      await page.locator('[aria-keyshortcuts="Control+Enter Meta+Enter"]').click()
      await expect.poll(() => planCalls.length).toBeGreaterThan(0)
      expect(planCalls[0]).toMatchObject({ method: 'POST', domain: 'odeme.example.com' })
      expect(planCalls[0].date).toMatch(/^\d{4}-\d{2}-\d{2}$/)
      await expect(page.locator('[data-slot="renewal-plan"]')).toHaveCount(0)
      await expect(plans.nth(1)).toHaveAttribute('data-state', 'set')

      // ── Takım hazırlık puanı + eğilim penceresi ──
      const teams = page.locator('[data-slot="pqp-teams"]')
      await expect(teams.locator('[data-slot="pqp-score-summary"]')).toBeVisible()
      const scores = teams.locator('[data-slot="pqp-team-score"]')
      await expect(scores).toHaveCount(3)
      await expect(scores.nth(0)).toHaveAttribute('data-tone', 'below')
      await expect(scores.nth(2)).toHaveAttribute('data-tone', 'met')
      await expect(teams.getByText(PQC_TEAM_LONG, { exact: true })).toBeVisible()
      expect(await clipped(teams), 'takım kartında kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(teams), 'takım kartı dokunma hedefleri').toEqual([])
      await scores.nth(0).click()
      const trend = page.locator('[data-slot="pqp-team-trend"]')
      await expect(trend).toHaveAttribute('data-state', 'ok', { timeout: 20_000 })
      await expect(page.locator('[data-slot="pqp-team-trend-target"]')).toContainText('90')
      const box = page.locator('[data-slot="dialog-content"]').last()
      expect(await box.evaluate((el) => el.scrollWidth - el.clientWidth), 'eğilim penceresi yatay taşıyor').toBeLessThanOrEqual(1)
      expect(await clipped(trend), 'eğilim penceresinde kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(box), 'eğilim penceresi dokunma hedefleri').toEqual([])
      await page.keyboard.press('Escape')
      await expect(trend).toHaveCount(0)

      // ── "Ne olursa" simülasyonu: salt okuma notu, CA seçimi, önce → sonra ──
      const sim = page.locator('[data-slot="pqp-sim"]')
      await sim.scrollIntoViewIfNeeded()
      await expect(sim.locator('[data-slot="pqp-sim-note"]')).toBeVisible()
      await sim.locator('[data-slot="pqp-sim-run"]').click()
      await expect(sim).toHaveAttribute('data-state', 'ok', { timeout: 20_000 })
      expect(simCalls[0]).toMatchObject({ target: 'chain' })
      expect(simCalls[0].scope).toBeUndefined()   // varsayılan kapsam (mine) gönderilmez
      expect(simCalls[0].ca).toMatch(/^CN=Kurumsal/)
      await expect(sim.locator('[data-slot="pqp-sim-row"][data-level="CRITICAL"]')).toHaveAttribute('data-after', '0')
      await noPageOverflow(page)
      expect(await clipped(sim), 'simülasyonda kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(sim), 'simülasyon dokunma hedefleri').toEqual([])

      // Seçili kayıtlar kipi: alan adı onay kutuları uzun adı sarar
      await sim.locator('[data-slot="pqp-sim-kind"]').getByRole('button', { name: /selected/i }).click()
      const domains = sim.locator('[data-slot="pqp-sim-domain"]')
      await expect(domains.first()).toBeVisible()
      await expect(sim.getByText(PQC_LONG_DOMAIN, { exact: false }).first()).toBeVisible()
      await noPageOverflow(page)
      expect(await clipped(sim), 'seçili kayıtlar kipinde kırpılan metin').toEqual([])
    })
  })
}
