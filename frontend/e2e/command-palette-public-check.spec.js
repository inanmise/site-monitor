// Komut paleti → oturumsuz SSL / TLS denetleyicisi (/check, 2026-12-10, kullanıcı kararı). Gerçek tarayıcıda, API mock'lu;
// dokunmatik telefon (390), dokunmatik tablet (768) ve masaüstü (1280):
//   - `public_check: true` iken Ctrl+K paletinin "Hızlı eylemler" grubunda "SSL / TLS denetleyicisi" satırı görünür; satır
//     ekrana sığar, metni kesilmez, dokunma hedefi ≥ 40 px; seçilince /check YENİ SEKMEDE açılır, palet kapanır;
//   - "tls" sorgusuyla da bulunur;
//   - `public_check` yoksa satır çizilmez.
import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'

const VIEWPORTS = [
  { name: 'telefon', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'laptop', width: 1280, height: 800, touch: false },
]

const ROW_TEXT = 'SSL / TLS denetleyicisi'

async function openApp(page, branding) {
  await page.addInitScript(() => localStorage.setItem('site-monitor-lang', 'tr'))
  await mockApi(page)
  // mockApi'den SONRA kaydedilen yol önce eşleşir
  await page.route((u) => new URL(u).pathname === '/api/branding', (route) => route.fulfill({
    status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: branding }),
  }))
  // Oturumsuz /check sayfası yeni sekmede açılır — yapılandırma ucu boş yanıt
  await page.context().route((u) => new URL(u).pathname.startsWith('/api/public/tls-check'), (route) => route.fulfill({
    status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: {} }),
  }))
  await page.goto('/?tab=dashboard')
  await page.locator('.app-main').waitFor({ timeout: 20_000 })
}

async function openPalette(page) {
  await page.evaluate(() => window.dispatchEvent(new CustomEvent('sm:palette')))
  await expect(page.locator('[data-command-palette]')).toBeVisible()
}

/** Hızlı eylemler grubundaki satır. */
const actionRow = (page) => page.locator('[cmdk-group]').filter({ has: page.locator('[cmdk-group-heading]', { hasText: 'Hızlı eylemler' }) })
  .locator('[cmdk-item]').filter({ hasText: ROW_TEXT })

for (const vp of VIEWPORTS) {
  test.describe(`komut paleti /check — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('satır görünür, sığar, kesilmez, ≥ 40 px; seçilince /check yeni sekmede açılır', async ({ page }) => {
      await openApp(page, { app_name: 'SiteMonitor', public_check: true })
      await openPalette(page)
      const row = actionRow(page)
      await expect(row).toHaveCount(1)
      await row.scrollIntoViewIfNeeded()
      await expect(row).toBeVisible()
      const m = await row.evaluate((el) => {
        const r = el.getBoundingClientRect()
        const clipped = []
        for (const n of el.querySelectorAll('span')) {
          if (n.closest('.sr-only')) continue
          if (n.children.length === 0 && n.textContent.trim() && n.scrollWidth > n.clientWidth + 1) clipped.push(n.textContent.trim())
        }
        return {
          left: r.left, right: r.right, height: r.height, clipped,
          pageOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
          coarse: matchMedia('(pointer: coarse)').matches,
        }
      })
      expect(m.pageOverflow, 'sayfa yatay taşıyor').toBeLessThanOrEqual(1)
      expect(m.left).toBeGreaterThanOrEqual(-1)
      expect(m.right).toBeLessThanOrEqual(vp.width + 1)
      expect(m.clipped, `kesilen metin: ${m.clipped.join(' | ')}`).toEqual([])
      expect(m.height).toBeGreaterThanOrEqual(40)
      if (vp.touch) expect(m.coarse).toBe(true)

      const [popup] = await Promise.all([page.context().waitForEvent('page'), row.click()])
      await popup.waitForLoadState('domcontentloaded')
      expect(new URL(popup.url()).pathname).toBe('/check')
      await expect(page.locator('[data-command-palette]')).toHaveCount(0)
      // Ana sekme yerinde kalır (çalışan oturum korunur)
      expect(new URL(page.url()).pathname).toBe('/')
      await popup.close()
    })

    test('"tls" sorgusuyla da bulunur', async ({ page }) => {
      await openApp(page, { app_name: 'SiteMonitor', public_check: true })
      await openPalette(page)
      await page.getByRole('combobox').fill('tls')
      await expect(actionRow(page)).toHaveCount(1)
    })

    test('public_check yoksa satır çizilmez', async ({ page }) => {
      await openApp(page, { app_name: 'SiteMonitor' })
      await openPalette(page)
      await expect(page.locator('[cmdk-group-heading]', { hasText: 'Hızlı eylemler' })).toBeVisible()
      await expect(page.locator('[cmdk-item]').filter({ hasText: ROW_TEXT })).toHaveCount(0)
    })
  })
}
