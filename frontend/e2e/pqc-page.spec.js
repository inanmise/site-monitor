import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, pqcOverview, pqcSeries, PQC_TEAM_LONG, PQC_LONG_DOMAIN } from './support/pqcMocks.js'
import fs from 'node:fs'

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

    // Paket D2 (2026-12-11): yenileme takvimi, günlük eğilim, Excel / PDF dışa aktarımı — gerçek indirme açılır
    test('takvim + eğilim + dışa aktarım sığar; Excel ve PDF gerçekten iner', async ({ page }) => {
      test.setTimeout(150_000)
      await mockApi(page)
      await mockPqc(page)
      await page.goto('/?tab=quantum')
      const root = page.locator('[data-slot="pqp-page"][data-state="ok"]')
      await expect(root).toBeVisible({ timeout: 20_000 })
      await expect(page.locator('[data-slot="pqp-expiry-month"]')).toHaveCount(3)
      await expect(page.locator('[data-slot="pqp-expiry-after"]')).toContainText('1')
      const trend = page.locator('[data-slot="pqp-trend"][data-state="ok"]')
      await expect(trend).toBeVisible()
      await expect(page.locator('[data-slot="pqp-trend-delta"]')).toHaveAttribute('data-dir', 'down')
      await trend.getByRole('button', { name: '30 days' }).click()
      await expect(page.locator('[data-slot="pqp-trend"][data-state="ok"]')).toBeVisible()
      await noPageOverflow(page)
      expect(await clipped(page.locator('[data-slot="pqp-expiry"]')), 'takvim kırpılmaz').toEqual([])
      expect(await clipped(page.locator('[data-slot="pqp-trend"]')), 'eğilim kırpılmaz').toEqual([])
      if (vp.touch) {
        const small = await root.evaluate((r) => [...r.querySelectorAll('button')]
          .filter((b) => b.offsetParent !== null)
          .map((b) => ({ t: (b.getAttribute('aria-label') || b.textContent || '').trim().slice(0, 40), h: b.getBoundingClientRect().height }))
          .filter((x) => x.h < 39))
        expect(small, 'küçük dokunma hedefleri').toEqual([])
        const exportH = await page.locator('[data-slot="pqp-export"]').evaluate((b) => b.getBoundingClientRect().height)
        expect(exportH).toBeGreaterThanOrEqual(39)
      }
      for (const fmt of ['xlsx', 'pdf']) {
        // Aynı açılır menüyü bir sayfada ikinci kez kullanmak Linux CI'da indirmeyi kaçırıyordu: her biçim temiz sayfada
        if (fmt !== 'xlsx') {
          await page.reload()
          await expect(root).toBeVisible({ timeout: 20_000 })
        }
        await page.locator('[data-slot="pqp-export"]').click()
        await expect(page.locator(`[role="menuitem"][data-format="${fmt}"]`)).toBeVisible()
        const [dl] = await Promise.all([
          page.waitForEvent('download', { timeout: 60_000 }).catch(async (e) => {
            // CI teşhisi: indirme başlamadıysa ekrandaki ileti ve adres hataya yazılır
            const notes = await page.locator('[data-sonner-toast], [role="status"], [role="alert"]').allInnerTexts().catch(() => [])
            throw new Error(`${fmt} indirmesi başlamadı — url=${page.url()} iletiler=${JSON.stringify(notes)}: ${e.message}`)
          }),
          page.locator(`[role="menuitem"][data-format="${fmt}"]`).click(),
        ])
        expect(dl.suggestedFilename()).toMatch(new RegExp(`quantum-transition.*\.${fmt}$`))
        const buf = fs.readFileSync(await dl.path())
        expect(buf.subarray(0, fmt === 'xlsx' ? 2 : 4).toString('latin1')).toBe(fmt === 'xlsx' ? 'PK' : '%PDF')
      }
      await page.screenshot({ path: `test-results/pqc-page-d2-${vp.name}.png`, fullPage: true })
    })

    test('eğilim bu sürümde yoksa / okunamazsa durum söylenir, sayfa çalışır', async ({ page }) => {
      test.setTimeout(90_000)
      await mockApi(page)
      await mockPqc(page, { seriesStatus: 404 })
      await page.goto('/?tab=quantum')
      await expect(page.locator('[data-slot="pqp-trend-unsupported"]')).toBeVisible({ timeout: 20_000 })
      await expect(page.locator('[data-slot="pqp-tile"]')).toHaveCount(6)
      await page.unrouteAll({ behavior: 'ignoreErrors' })
      await mockApi(page)
      await mockPqc(page, { series: pqcSeries(1) })
      await page.reload()
      await expect(page.locator('[data-slot="pqp-trend-collecting"]')).toBeVisible({ timeout: 20_000 })
      await expect(page.locator('[data-slot="pqp-trend-delta"]')).toHaveCount(0)
    })
  })
}
