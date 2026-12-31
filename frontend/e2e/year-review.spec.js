import { test, expect } from '@playwright/test'
import fs from 'node:fs'
import { mockApi } from './support/monitorMocks.js'
import { mockYearReview, yrData, YR_TEAM_LONG } from './support/yearReviewMocks.js'
import { VIEWPORTS, checkLayout, expectInViewport, settle } from './support/layoutAudit.js'

// 2026-12-31 (Yıl Özeti): telefon 390 ve tablet 768 GERÇEK dokunmatik, dizüstü 1280. Ölçülen: sayfa taşmaz, ad ve uzun
// metin kırpılmaz, dokunmatikte hedefler ≥ 40 px; gerçek PDF / PNG / .eml indirmesi dosya imzasıyla denetlenir (API
// sahte); eski pod (404) "bu sürümde yok" der; ADMIN olmayan rol sekmeyi görmez ve uca istek atmaz.

async function openPage(page, opts = {}) {
  await mockApi(page, opts.api || {})
  const calls = []
  await mockYearReview(page, { calls, ...(opts.yr || {}) })
  await page.goto('/?tab=yearreview')
  return calls
}

async function waitAnimations(page) {
  await page.waitForFunction(() => document.getAnimations().every((a) => a.playState !== 'running'), null, { timeout: 5_000 })
}

async function openExportMenu(page, vp) {
  await page.locator('[data-slot="yr-export"]').click()
  const items = page.locator('[role="menuitem"][data-format]')
  await expect(items).toHaveCount(3)
  if (vp.touch) {
    await waitAnimations(page)
    const small = await items.evaluateAll((els) => els.map((e) => ({ f: e.dataset.format, h: e.getBoundingClientRect().height }))
      .filter((x) => x.h < 39))
    expect(small, 'small menu items').toEqual([])
  }
  return items
}

async function download(page, format) {
  const [dl] = await Promise.all([
    page.waitForEvent('download', { timeout: 60_000 }).catch(async (e) => {
      const toasts = await page.locator('[data-sonner-toast], [role="status"]').allInnerTexts().catch(() => [])
      throw new Error(`no download for ${format}: ${e.message} | toasts: ${JSON.stringify(toasts)}`)
    }),
    page.locator(`[role="menuitem"][data-format="${format}"]`).click(),
  ])
  const file = await dl.path()
  return { name: dl.suggestedFilename(), buf: fs.readFileSync(file) }
}

for (const vp of VIEWPORTS) {
  test.describe(`Yıl Özeti — ${vp.name}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('page fits: sections, long team names, no clipping, touch targets', async ({ page }) => {
      await openPage(page)
      await expect(page.locator('[data-slot="yr-content"]')).toBeVisible({ timeout: 30_000 })
      await expect(page.locator('[data-slot="yr-hero"]')).toBeVisible()
      await expect(page.locator('[data-slot="yr-group"]')).toHaveCount(4)
      await expect(page.locator('[data-slot="yr-year-state"]')).toHaveAttribute('data-state', 'live')
      await expect(page.locator('[data-slot="yr-invite"]')).toBeVisible()
      // Gerçek uzunlukta takım adı tam görünür (sararak)
      await expect(page.getByText(YR_TEAM_LONG).first()).toBeVisible()
      await checkLayout(page, `${vp.name} page`, '[data-slot="yr-page"]')
    })

    test('texts dialog fits the screen', async ({ page }) => {
      await openPage(page)
      await expect(page.locator('[data-slot="yr-content"]')).toBeVisible({ timeout: 30_000 })
      await page.locator('[data-slot="yr-admin"]').click()
      const item = page.locator('[role="menuitem"][data-action="texts"]')
      await expect(item).toBeVisible()
      if (vp.touch) {
        await waitAnimations(page)
        const h = await item.evaluate((e) => e.getBoundingClientRect().height)
        expect(h, 'admin menu item height').toBeGreaterThanOrEqual(39)
      }
      await item.click()
      const dialog = page.locator('[role="dialog"]').filter({ has: page.locator('[data-slot="yr-texts-save"]') })
      await expect(dialog).toBeVisible({ timeout: 15_000 })
      await settle(page)
      await expectInViewport(dialog, vp, `${vp.name} texts dialog`)
      const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
      expect(overflow, 'page overflow with dialog').toBeLessThanOrEqual(1)
    })

    test('real PDF, PNG and .eml downloads', async ({ page }) => {
      test.setTimeout(150_000)
      await openPage(page)
      await expect(page.locator('[data-slot="yr-content"]')).toBeVisible({ timeout: 30_000 })

      await openExportMenu(page, vp)
      const pdf = await download(page, 'pdf')
      expect(pdf.buf.subarray(0, 4).toString('latin1'), 'PDF signature').toBe('%PDF')
      expect(pdf.name).toMatch(/\.pdf$/)
      expect(pdf.buf.length).toBeGreaterThan(5_000)

      // Aynı menüden ikinci indirme Linux CI'da güvenilmez — sayfayı yeniden aç
      await page.reload()
      await expect(page.locator('[data-slot="yr-content"]')).toBeVisible({ timeout: 30_000 })
      await openExportMenu(page, vp)
      const png = await download(page, 'png')
      expect([...png.buf.subarray(0, 8)], 'PNG signature').toEqual([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a])
      expect(png.name).toMatch(/\.png$/)
      expect(png.buf.length).toBeGreaterThan(5_000)

      await page.reload()
      await expect(page.locator('[data-slot="yr-content"]')).toBeVisible({ timeout: 30_000 })
      await openExportMenu(page, vp)
      const eml = await download(page, 'eml')
      expect(eml.name).toBe('site-monitor-yil-ozeti-2026.eml')
      expect(eml.buf.toString('utf8')).toContain('MIME-Version: 1.0')
    })

    test('old server (404) says "not in this version"', async ({ page }) => {
      await openPage(page, { yr: { yearsStatus: 404 } })
      const problem = page.locator('[data-slot="yr-years-problem"]')
      await expect(problem).toBeVisible({ timeout: 30_000 })
      await expect(problem).toHaveAttribute('data-kind', 'unsupported')
      await checkLayout(page, `${vp.name} old server`, '[data-slot="yr-page"]')
    })
  })
}

test.describe('Yıl Özeti — rules', () => {
  test.use({ viewport: { width: 1280, height: 900 } })

  test('unreadable section is never shown as zero', async ({ page }) => {
    await openPage(page, { yr: { data: yrData({ sections: { alarms: { state: 'unreadable' } } }) } })
    await expect(page.locator('[data-slot="yr-content"]')).toBeVisible({ timeout: 30_000 })
    const card = page.locator('[data-slot="yr-section"][data-key="alarms"]')
    await expect(card).toBeVisible()
    await expect(card).toHaveAttribute('data-state', 'unreadable')
  })

  test('non-admin role does not see the tab and sends no request', async ({ page }) => {
    const calls = await openPage(page, { api: { role: 'USER', globalAdmin: false } })
    await page.waitForLoadState('networkidle')
    await expect(page.locator('[data-slot="yr-page"]')).toHaveCount(0)
    expect(calls, 'year-review requests').toEqual([])
  })
})
