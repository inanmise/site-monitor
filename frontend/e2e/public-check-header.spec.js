// /check sayfa başlığı dar ekranda (2026-12-24, mweb incelemesi): 360 px telefonda dil ve "Giriş" düğmeleri ekranın
// SAĞINDAN taşıyordu (sayfa kökü `overflow-x-hidden` olduğu için yatay kaydırma da yoktu — düğme görünmez oluyordu)
// ve uzun uygulama adı `truncate` ile kesiliyordu.
//
// Gerçek tarayıcıda, API mock'lu; dokunmatik 360 / 390 / 768, masaüstü 700 ve 1280, TR ve EN, gerçek uzunlukta bir ad:
//   - dil ve giriş düğmeleri ekran içinde; başlık taşmaz, metin kesilmez, dokunma hedefleri ≥ 40 px;
//   - ad tam görünür (sarar, üç nokta yok);
//   - telefonda (< 640) dil düğmesi yalnız simge ama erişilebilir adı dil adı; giriş kısa etiket ("Giriş yap" /
//     "Sign in"), erişilebilir adı görünen etiket; geniş ekranda uzun etiket.
import { test, expect } from '@playwright/test'
import { expectInViewport, expectLayout, json } from './support/gateChecks.js'

const LONG_APP = 'Kurumsal Dijital Kanallar Site İzleme ve Sertifika Takip Platformu'

const VIEWPORTS = [
  { name: 'phone-360', width: 360, height: 780, touch: true },
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  // Geniş etiketin göründüğü en dar aralık (640–767): uzun adla giriş düğmesi sarar, taşmaz
  { name: 'narrow-desktop', width: 700, height: 900, touch: false },
  { name: 'laptop', width: 1280, height: 900, touch: false },
]

async function mockCheckApi(page, appName) {
  await page.route((u) => new URL(u).pathname.startsWith('/api/'), async (route) => {
    const p = new URL(route.request().url()).pathname
    if (p === '/api/branding') return route.fulfill(json({ success: true, data: { app_name: appName, public_check: true } }))
    if (p === '/api/public/tls-check/config') return route.fulfill(json({ success: true, data: { proxy_available: false, apm_links: [] } }))
    if (p === '/api/public/pqc-summary') return route.fulfill(json({ success: false, code: 'PQC_SUMMARY_DISABLED', error: 'off' }, 404))
    if (p === '/api/me') return route.fulfill(json({ success: false, error: 'Not authenticated' }, 401))
    return route.fulfill(json({ success: true, data: {} }))
  })
}

for (const vp of VIEWPORTS) {
  for (const lang of ['tr', 'en']) {
    test.describe(`/check başlığı — ${vp.name} ${vp.width} ${lang}`, () => {
      test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

      for (const appName of ['SiteMonitor', LONG_APP]) {
        test(`${appName.length > 20 ? 'uzun ad' : 'kısa ad'}: düğmeler ekranda, ad kesilmez, hedefler ≥ 40 px`, async ({ page }) => {
          test.setTimeout(90_000)
          await page.addInitScript((l) => localStorage.setItem('site-monitor-lang', l), lang)
          await mockCheckApi(page, appName)
          await page.goto('/check')
          const header = page.locator('[data-slot="pcheck-header"]')
          await expect(header).toBeVisible({ timeout: 30_000 })
          const name = page.locator('[data-slot="pcheck-app-name"]')
          await expect(name).toHaveText(appName)

          const langBtn = page.locator('[data-slot="pcheck-lang"]')
          const login = page.locator('[data-slot="pcheck-login"]')
          await expectInViewport(langBtn, vp.width, `dil düğmesi @${vp.name}`)
          await expectInViewport(login, vp.width, `giriş düğmesi @${vp.name}`)
          await expectInViewport(name, vp.width, `uygulama adı @${vp.name}`)
          // Ad tam görünür: üç nokta / tek satıra zorlama yok
          const nameStyle = await name.evaluate((el) => {
            const s = getComputedStyle(el)
            return { overflow: el.scrollWidth - el.clientWidth, ellipsis: s.textOverflow, nowrap: s.whiteSpace }
          })
          expect(nameStyle.overflow).toBeLessThanOrEqual(1)
          expect(nameStyle.ellipsis).not.toBe('ellipsis')
          expect(nameStyle.nowrap).not.toBe('nowrap')

          // Erişilebilir adlar görünen etiketlerle uyumlu
          const otherLang = lang === 'tr' ? 'English' : 'Türkçe'
          await expect(langBtn).toHaveAccessibleName(otherLang)
          const narrow = vp.width < 640
          if (narrow) {
            await expect(login).toHaveAccessibleName(lang === 'tr' ? 'Giriş yap' : 'Sign in')
            // Metin sr-only (Playwright 1 px kırpılmış öğeyi "görünür" sayar) — düğme yalnız simge kadar geniş
            const box = await langBtn.boundingBox()
            expect(box.width, `dil düğmesi yalnız simge @${vp.name}`).toBeLessThanOrEqual(44)
          } else {
            await expect(login).not.toHaveAccessibleName(lang === 'tr' ? 'Giriş yap' : 'Sign in')
            await expect(langBtn.getByText(otherLang)).toBeVisible()
          }

          await expectLayout(page, '[data-slot="pcheck-header"]', { touch: vp.touch, label: `başlık @${vp.name} ${lang}` })
        })
      }
    })
  }
}
