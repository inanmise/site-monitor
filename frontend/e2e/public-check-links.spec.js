// /check oturumsuz SSL / TLS denetleyicisine hızlı geçiş (2026-12-10, kullanıcı isteği: "check denetleyicisine hızlı bir geçiş
// için ana sayfadan düzgün bir şekilde bağlantı verelim").
//
// Gerçek tarayıcıda, API mock'lu; dokunmatik telefon (390), dokunmatik tablet (768) ve masaüstü (1280):
//   - giriş sayfası: `public_check: true` iken tanıtım alanında başlığın altında "Giriş yapmadan SSL / TLS denetimi yap" kartı ilk ekranda görünür, aynı
//     sekmede /check'e götürür; kart ekrana sığar, metni kesilmez, dokunma hedefi ≥ 40 px; `public_check` yoksa çizilmez;
//   - uygulama içi: kenar menünün alt bölümünde (telefonda çekmecede) "SSL / TLS denetleyicisi" öğesi /check'i yeni sekmede
//     açar (target=_blank, rel=noopener noreferrer); daraltılmış (ikon) menüde de var; taşma / kırpma yok.
import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'

const VIEWPORTS = [
  { name: 'telefon', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'laptop', width: 1280, height: 800, touch: false },
]

const LOGIN_LINK = '[data-slot="login-public-check"]'
const NAV_LINK = '[data-nav-external="public-check"]'

/** Giriş sayfası için en küçük API taklidi: oturum yok (401), branding `public_check` taşır, geri kalanı boş yanıt. */
async function mockLoginApi(page, branding) {
  await page.route((u) => new URL(u).pathname.startsWith('/api/'), async (route) => {
    const p = new URL(route.request().url()).pathname
    if (p === '/api/branding') {
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: branding }) })
    }
    if (p === '/api/me') {
      return route.fulfill({ status: 401, contentType: 'application/json', body: JSON.stringify({ success: false, error: 'Unauthorized' }) })
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: {} }) })
  })
}

/** Öğenin kutusu, kesilen metin parçaları ve sayfa yatay taşması. */
function measure(sel) {
  const el = document.querySelector(sel)
  if (!el) return null
  const r = el.getBoundingClientRect()
  const clipped = []
  for (const n of el.querySelectorAll('span')) {
    if (n.closest('.sr-only')) continue
    if (n.children.length === 0 && n.textContent.trim() && n.scrollWidth > n.clientWidth + 1) clipped.push(n.textContent.trim())
    if (getComputedStyle(n).textOverflow === 'ellipsis' && n.scrollWidth > n.clientWidth + 1) clipped.push(`…${n.textContent.trim()}`)
  }
  return {
    left: r.left, right: r.right, width: r.width, height: r.height,
    clipped,
    pageOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
    coarse: matchMedia('(pointer: coarse)').matches,
  }
}

for (const vp of VIEWPORTS) {
  test.describe(`/check bağlantısı — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('giriş sayfası: kart görünür, sığar, kesilmez, ≥ 40 px; aynı sekmede /check açar', async ({ page }) => {
      await page.addInitScript(() => localStorage.setItem('site-monitor-lang', 'tr'))
      await mockLoginApi(page, { app_name: 'SiteMonitor', public_check: true })
      await page.goto('/')
      await page.waitForSelector('#lp-user')
      const link = page.locator(LOGIN_LINK)
      await expect(link).toBeVisible()
      await expect(link).toHaveAttribute('href', '/check')
      expect(await link.getAttribute('target')).toBeNull()
      await expect(link).toContainText('Giriş yapmadan SSL / TLS denetimi yap')
      await expect(link).toContainText('kuantum sonrası')
      await link.scrollIntoViewIfNeeded()

      const m = await page.evaluate(measure, LOGIN_LINK)
      expect(m.pageOverflow, 'sayfa yatay taşıyor').toBeLessThanOrEqual(1)
      expect(m.left).toBeGreaterThanOrEqual(-1)
      expect(m.right).toBeLessThanOrEqual(vp.width + 1)
      expect(m.clipped, `kesilen metin: ${m.clipped.join(' | ')}`).toEqual([])
      expect(m.height).toBeGreaterThanOrEqual(40)
      // İlk bakışta görünür (2026-12-10): tanıtım alanında başlığın altında — sayfa kaydırılmadan ekranın içinde,
      // telefonda / tablette formdan ÖNCE (üst bant), geniş ekranda sol sütunda
      await page.evaluate(() => window.scrollTo(0, 0))
      const linkBox = await link.evaluate((a) => { const r = a.getBoundingClientRect(); return { top: r.top, bottom: r.bottom } })
      expect(linkBox.bottom, 'bağlantı ilk ekranın dışında').toBeLessThanOrEqual(vp.height)
      expect(await link.evaluate((a) => !!a.closest('.lp-left'))).toBe(true)

      await link.click()
      await expect(page).toHaveURL(/\/check$/)
      await expect(page.locator('[data-slot="public-check-page"]')).toBeVisible({ timeout: 20_000 })
    })

    test('giriş sayfası: public_check yoksa kart çizilmez', async ({ page }) => {
      await mockLoginApi(page, { app_name: 'SiteMonitor' })
      await page.goto('/')
      await page.waitForSelector('#lp-user')
      await page.waitForLoadState('networkidle')
      await expect(page.locator(LOGIN_LINK)).toHaveCount(0)
    })

    test('uygulama içi: kenar menüde yeni sekmede açılan /check öğesi; taşma / kırpma yok', async ({ page }) => {
      await page.addInitScript(() => localStorage.setItem('site-monitor-lang', 'tr'))
      await mockApi(page)
      // mockApi'den SONRA kaydedilen yol önce eşleşir
      await page.route((u) => new URL(u).pathname === '/api/branding', (route) => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ success: true, data: { app_name: 'SiteMonitor', public_check: true } }),
      }))
      await page.goto('/?tab=dashboard')
      await page.locator('.app-main').waitFor({ timeout: 20_000 })
      if (vp.width < 768) {
        await page.locator('[data-sidebar="trigger"]').first().click()
        await expect(page.locator('[data-mobile="true"][data-slot="sidebar"]')).toBeVisible()
      }
      const link = page.locator(NAV_LINK).last()
      await expect(link).toBeVisible()
      await expect(link).toHaveAttribute('href', '/check')
      await expect(link).toHaveAttribute('target', '_blank')
      await expect(link).toHaveAttribute('rel', 'noopener noreferrer')
      await expect(link).toHaveAccessibleName(/SSL \/ TLS denetleyicisi.*yeni sekmede/)

      const m = await page.evaluate((sel) => {
        const all = [...document.querySelectorAll(sel)].filter((e) => e.getBoundingClientRect().width > 1)
        const el = all[all.length - 1]
        const bar = el.closest('[data-slot="sidebar"]')?.querySelector('[data-sidebar="sidebar"]') || el.closest('[data-slot="sidebar"]')
        const r = el.getBoundingClientRect()
        const b = bar.getBoundingClientRect()
        const clipped = []
        for (const n of el.querySelectorAll('span')) {
          if (n.closest('.sr-only') || n.classList.contains('sr-only')) continue
          if (n.textContent.trim() && n.scrollWidth > n.clientWidth + 1) clipped.push(n.textContent.trim())
        }
        return { left: r.left, right: r.right, height: r.height, barLeft: b.left, barRight: b.right, clipped,
          pageOverflow: document.documentElement.scrollWidth - document.documentElement.clientWidth }
      }, NAV_LINK)
      expect(m.pageOverflow).toBeLessThanOrEqual(1)
      expect(m.left).toBeGreaterThanOrEqual(m.barLeft - 1)
      expect(m.right).toBeLessThanOrEqual(m.barRight + 1)
      expect(m.clipped, `kesilen metin: ${m.clipped.join(' | ')}`).toEqual([])
      expect(m.height).toBeGreaterThanOrEqual(40)

      // Yeni sekmede açılır; mevcut sayfa yerinde kalır
      const [popup] = await Promise.all([page.context().waitForEvent('page'), link.click()])
      await popup.waitForLoadState('domcontentloaded')
      expect(new URL(popup.url()).pathname).toBe('/check')
      await expect(page).toHaveURL(/tab=dashboard/)
      await popup.close()
    })

    if (vp.width >= 1024) {
      test('uygulama içi: daraltılmış (ikon) menüde de öğe var', async ({ page }) => {
        await mockApi(page)
        await page.route((u) => new URL(u).pathname === '/api/branding', (route) => route.fulfill({
          status: 200, contentType: 'application/json',
          body: JSON.stringify({ success: true, data: { public_check: true } }),
        }))
        await page.goto('/?tab=dashboard')
        await page.locator('.app-main').waitFor({ timeout: 20_000 })
        await page.keyboard.press('Control+b')
        await expect(page.locator('[data-slot="sidebar"][data-state="collapsed"]')).toHaveCount(1)
        const link = page.locator(NAV_LINK)
        await expect(link).toBeVisible()
        // Daraltma 200 ms'lik genişlik geçişiyle biter — ölçüm geçiş bitene dek beklenir (anlık ölçüm titrekti)
        await expect.poll(() => link.evaluate((a) => a.getBoundingClientRect().width), { timeout: 5_000 }).toBeLessThanOrEqual(40)
      })
    }
  })
}
