import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, pqcOverview, PQC_TEAM_LONG, PQC_LONG_DOMAIN } from './support/pqcMocks.js'

// 2026-12-11 (kuantum geçişi paket D — analiz sayfası `?tab=quantum`): geri sayım, seviye kutucukları, nedenler,
// anahtar değişimi, zincir / CA, katman, takım ve eylem listesi; gerçek uzunlukta takım / CA / alan adı. Telefon 390 ve
// tablet 768 GERÇEK dokunmatik, masaüstü 1280: yatay taşma yok, kırpılma yok, dokunma hedefleri ≥ 40 px; kutucuk
// Tüm Sertifikalar'ı aynı süzgeçle açar.
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]

async function noPageOverflow(page) {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
  expect(overflow, 'yatay taşma').toBeLessThanOrEqual(1)
}

/** Kırpılmış metin: kutusundan geniş / taşan yaprak öğe (yalnız ekran okuyucu metni hariç). */
async function clipped(locator) {
  return locator.evaluate((root) => [...root.querySelectorAll('*')]
    .filter((el) => !el.closest('.sr-only') && el.children.length === 0 && el.textContent.trim())
    .filter((el) => el.scrollWidth - el.clientWidth > 1)
    .map((el) => el.textContent.trim().slice(0, 60)))
}

for (const vp of VIEWPORTS) {
  test.describe(`kuantum geçişi sayfası (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('özet sayfası sığar; kutucuk Tüm Sertifikalar süzgecini açar', async ({ page }) => {
      test.setTimeout(120_000)
      const calls = []
      await mockApi(page)
      await mockPqc(page, { calls })
      await page.goto('/?tab=quantum')
      const root = page.locator('[data-slot="pqp-page"][data-state="ok"]')
      await expect(root).toBeVisible({ timeout: 20_000 })
      await expect(page.locator('[data-slot="pqp-days"]')).toHaveText('94 days left')
      await expect(page.locator('[data-slot="pqp-tile"]')).toHaveCount(6)
      await expect(page.locator('[data-slot="pqp-team"]')).toHaveCount(3)
      await expect(page.getByText(PQC_TEAM_LONG).first()).toBeVisible()
      await expect(page.getByText(PQC_LONG_DOMAIN)).toBeVisible()
      await noPageOverflow(page)
      expect(await clipped(root), 'kırpılan metin').toEqual([])

      if (vp.touch) {
        const small = await root.evaluate((r) => [...r.querySelectorAll('button')]
          .filter((b) => b.offsetParent !== null)
          .map((b) => ({ t: (b.getAttribute('aria-label') || b.textContent || '').trim().slice(0, 40), h: b.getBoundingClientRect().height }))
          .filter((x) => x.h < 39))
        expect(small, 'küçük dokunma hedefleri').toEqual([])
      }
      // Takım tablosu yalnız geniş kapsayıcıda
      const layout = await page.locator('[data-slot="pqp-teams"] [data-layout]').getAttribute('data-layout')
      expect(layout).toBe(vp.width >= 1280 ? 'table' : 'cards')
      await page.screenshot({ path: `test-results/pqc-page-${vp.name}.png`, fullPage: true })

      await page.locator('[data-slot="pqp-tile"][data-level="CRITICAL"]').click()
      await expect.poll(() => new URL(page.url()).searchParams.get('tab')).toBe('all')
      expect(new URL(page.url()).searchParams.get('c_pq')).toBe('CRITICAL')
      expect(calls.length).toBeGreaterThanOrEqual(1)
    })

    test('okunamayan özet: hata + yeniden dene, sayı gösterilmez', async ({ page }) => {
      test.setTimeout(90_000)
      await mockApi(page)
      await mockPqc(page, { status: 500 })
      await page.goto('/?tab=quantum')
      await expect(page.getByText("The quantum transition summary couldn't be read")).toBeVisible({ timeout: 20_000 })
      await expect(page.locator('[data-slot="pqp-tile"]')).toHaveCount(0)
      await page.unroute((u) => new URL(u).pathname === '/api/pqc/overview')
      await mockPqc(page, { data: pqcOverview({ days_left: 10 }) })
      await page.locator('[data-slot="pqp-retry"]').click()
      await expect(page.locator('[data-slot="pqp-days"]')).toHaveText('10 days left')
      await expect(page.locator('[data-slot="pqp-hero"]')).toHaveAttribute('data-tone', 'danger')
      await noPageOverflow(page)
    })
  })
}
