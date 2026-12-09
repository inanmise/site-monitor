// D3 paketi (2026-12-03) — ilk hafta ve erişilebilirlik, gerçek tarayıcıda üç boyutta (390 / 768 dokunmatik, 1280):
//  - "İçeriğe geç": ilk Tab ile görünür olur (görünüm alanında, ≥ 40 px), Enter odağı <main>'e taşır, adres değişmez;
//  - klavyeyle menüden sekme açılınca odak yeni sayfanın başlığına (tek h1) gelir; fareyle açılınca gelmez (1280);
//  - giriş ekranında Caps Lock açıkken parola alanının altında uyarı + canlı bölge; giriş isteği değişmez;
//  - Yardım: kılavuzda arama (Türkçe katlama) + sonuçtan bölüme gitme, okur görünümü;
//  - boş izleme sayfası ve boş Sertifika Panosu eylemli; sertifikasız + izlemeli takımda tek seferlik açılış önerisi.
// API tümüyle mock — gerçek kişi / kurum adı yok.
import { test, expect } from '@playwright/test'
import { mockApi, MONITORS } from './support/monitorMocks.js'
import { GATE_VIEWPORTS, expectLayout, expectInViewport, json } from './support/gateChecks.js'

/**
 * Sertifika listesi OKUNDU ve boş (yanıtta `timestamp` var — App ilk yüklemeyi ancak onunla bitmiş sayar; ortak sahte
 * gövdede yok, liste "yükleniyor"da kalırdı). Pasif liste ortak sahtede `[]` (okundu) — eylemli boş durum yalnız ikisi de
 * okunup boşsa çıkar.
 */
async function mockEmptyCerts(page) {
  await page.route((u) => new URL(u).pathname === '/api/certificates', (route) =>
    route.fulfill(json({ success: true, data: [], timestamp: new Date().toISOString() })))
}

/** Sertifika Panosu açık (sertifika yok): eylemli boş durum ya da başlıktaki sayı. */
const DASH_READY = '[data-slot="dash-empty"], [data-slot="dash-cert-count"]'

for (const vp of GATE_VIEWPORTS) {
  test.describe(`D3 ilk hafta + erişilebilirlik — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('İçeriğe geç: ilk Tab ile görünür, Enter odağı sayfa gövdesine taşır, adres değişmez', async ({ page }) => {
      test.setTimeout(90_000)
      await mockApi(page)
      await page.goto('/?tab=dashboard')
      await expect(page.locator(DASH_READY).first()).toBeVisible({ timeout: 30_000 })
      await page.locator('body').focus()
      await page.keyboard.press('Tab')
      const skip = page.locator('[data-slot="skip-to-content"]')
      await expect(skip).toBeFocused()
      await expect(skip).toBeVisible()
      await expectInViewport(skip, vp.width, 'içeriğe geç')
      const box = await skip.boundingBox()
      expect(box.height, 'içeriğe geç yüksekliği').toBeGreaterThanOrEqual(40)
      const before = page.url()
      await page.keyboard.press('Enter')
      // Odak <main> içindeki sayfa gövdesine (.app-body) gelir — telefon üst çubuğu atlanır
      await expect.poll(() => page.evaluate(() => {
        const a = document.activeElement
        return !!a && a.classList.contains('app-body') && a.closest('#main-content') != null
      })).toBe(true)
      expect(page.url()).toBe(before)
      // Bir sonraki Tab menü düğmesine / üst çubuğa değil, sayfa içeriğine gider
      await page.keyboard.press('Tab')
      await expect.poll(() => page.evaluate(() => {
        const a = document.activeElement
        return !!a && a.closest('.app-body') != null
      })).toBe(true)
      // Geçici tabindex odak çıkınca silinir
      await expect.poll(() => page.evaluate(() => document.querySelector('#main-content .app-body').hasAttribute('tabindex'))).toBe(false)
    })

    test('her sayfada tek h1 (sayfa başlığı)', async ({ page }) => {
      test.setTimeout(90_000)
      await mockApi(page)
      for (const tab of ['dashboard', 'http', 'alerthistory', 'help']) {
        await page.goto(`/?tab=${tab}`)
        await expect(page.locator('h1[data-slot="page-title"]')).toBeVisible({ timeout: 30_000 })
        expect(await page.locator('h1:visible').count(), `${tab}: h1 sayısı`).toBe(1)
      }
    })

    test('giriş: Caps Lock açıkken uyarı ve canlı bölge; kapalıyken yok; giriş gövdesi değişmez', async ({ page }) => {
      test.setTimeout(90_000)
      await mockApi(page)
      const logins = []
      await page.route((u) => new URL(u).pathname.startsWith('/api/'), async (route) => {
        const req = route.request()
        const p = new URL(req.url()).pathname
        if (p === '/api/me') return route.fulfill(json({ success: false, error: 'Not authenticated' }, 401))
        if (p === '/api/public/login-methods') return route.fulfill(json({ success: true, ldap: true, otp_push: false, otp_email: false }))
        if (p === '/api/login' && req.method() === 'POST') {
          logins.push(JSON.parse(req.postData() || '{}'))
          return route.fulfill(json({ success: false, error: 'Kullanıcı adı veya şifre hatalı' }, 401))
        }
        return route.fallback()
      })
      await page.goto('/')
      const pass = page.locator('#lp-pass')
      await expect(pass).toBeVisible({ timeout: 30_000 })
      const live = page.locator('[data-slot="caps-lock-live"]')
      await expect(live).toHaveAttribute('aria-live', 'polite')
      await expect(live).toHaveText('')
      // Gerçek tarayıcının getModifierState'i: Chromium KeyboardEventInit `modifierCapsLock` destekler
      await pass.evaluate((el) => el.dispatchEvent(new KeyboardEvent('keydown', { key: 'A', bubbles: true, modifierCapsLock: true })))
      const hint = page.locator('[data-slot="caps-lock-hint"]')
      await expect(hint).toBeVisible()
      await expect(hint).toHaveText(/Caps Lock/)
      await expect(live).toHaveText(/Caps Lock/)
      await expectInViewport(hint, vp.width, 'Caps Lock uyarısı')
      await expectLayout(page, '[data-slot="caps-lock-hint"]', { touch: false, label: `Caps Lock @${vp.name}` })
      await pass.evaluate((el) => el.dispatchEvent(new KeyboardEvent('keyup', { key: 'CapsLock', bubbles: true, modifierCapsLock: false })))
      await expect(hint).toHaveCount(0)
      await page.locator('#lp-user').fill('demo')
      await pass.fill('PAROLA-1')
      await pass.press('Enter')
      await expect.poll(() => logins.length).toBe(1)
      expect(JSON.stringify(logins[0])).toContain('PAROLA-1')
    })

    test('Yardım: Türkçe katlamayla arama, sonuçtan bölüme gidip başlığa odak; okur görünümü', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await page.addInitScript(() => { try { localStorage.setItem('site-monitor-lang', 'tr') } catch { /* yoksay */ } })
      await page.goto('/?tab=help')
      const search = page.locator('[data-slot="help-search"]')
      await expect(search).toBeVisible({ timeout: 30_000 })
      await search.fill('BAKIM PENCERE')
      const results = page.locator('[data-slot="help-search-result"]')
      await expect(results.first()).toBeVisible()
      await expect(page.locator('[data-slot="help-search-live"]')).toHaveText(/bölüm bulundu/)
      await expectLayout(page, '[data-slot="help-tools"], [data-slot="help-search-results"]', { touch: vp.touch, label: `yardım araması @${vp.name}` })
      const id = await results.first().getAttribute('data-id')
      await results.first().click()
      await expect.poll(() => page.evaluate(() => document.activeElement?.id)).toBe(id)
      // Görünüm: Yönetim ve operasyon — kullanıcı bölümü (§14 Ekranlar) düşer, aramada da bulunmaz
      await search.fill('')
      await page.getByRole('button', { name: /^Yönetim ve operasyon$/ }).click()
      await search.fill('içeriğe geç')
      await expect(page.locator('[data-slot="help-search-empty"]')).toBeVisible()
      await page.getByRole('button', { name: /^Tümü$/ }).click()
      await expect(results.first()).toBeVisible()
    })

    test('boş izleme sayfası: ilk izlemeni ekle / CSV / kılavuz düğmeleri iş yapar', async ({ page }) => {
      test.setTimeout(90_000)
      await mockApi(page, { monitors: { ...MONITORS, http: [] } })
      await page.goto('/?tab=http')
      const empty = page.locator('[data-slot="mon-empty"][data-type="http"]')
      await expect(empty).toBeVisible({ timeout: 30_000 })
      await expect(empty.locator('[data-slot="mon-empty-add"]')).toBeVisible()
      await expect(empty.locator('[data-slot="mon-empty-csv"]')).toBeVisible()
      await expectLayout(page, '[data-slot="mon-empty"]', { touch: vp.touch, label: `boş HTTP sayfası @${vp.name}` })
      await empty.locator('[data-slot="mon-empty-guide"]').click()
      const drawer = page.getByRole('dialog')
      await expect(drawer).toBeVisible()
      await expect(drawer).toContainText(/14\.14/)
      await page.keyboard.press('Escape')
      await expect(drawer).toHaveCount(0)
      await empty.locator('[data-slot="mon-empty-add"]').click()
      await expect(page.getByRole('dialog')).toBeVisible()
    })

    test('boş Sertifika Panosu + tek seferlik açılış önerisi: kabul tercihi yazar, Şimdi aç götürür', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockEmptyCerts(page)
      const tourPosts = []
      const prefPuts = []
      await page.route((u) => new URL(u).pathname.startsWith('/api/'), async (route) => {
        const req = route.request()
        const p = new URL(req.url()).pathname
        if (p === '/api/me/tour' && req.method() !== 'GET') {
          tourPosts.push(JSON.parse(req.postData() || '{}'))
          return route.fulfill(json({ success: true, tour: { status: 'dismissed', version: 99, checklist: { 'landing-suggest': true } } }))
        }
        if (p === '/api/me/preferences' && req.method() === 'PUT') prefPuts.push(JSON.parse(req.postData() || '{}'))
        return route.fallback()
      })
      await page.goto('/?tab=dashboard')
      const empty = page.locator('[data-slot="dash-empty"]')
      await expect(empty).toBeVisible({ timeout: 30_000 })
      await expect(empty.locator('[data-slot="dash-empty-add"]')).toBeVisible()
      await expect(empty.locator('[data-slot="dash-empty-monitoring"]')).toBeVisible()
      const card = page.locator('[data-slot="landing-suggest"]')
      await expect(card).toBeVisible({ timeout: 30_000 })
      await expectInViewport(card, vp.width, 'açılış önerisi')
      await expectLayout(page, '[data-slot="landing-suggest"], [data-slot="dash-empty"]', { touch: vp.touch, label: `açılış önerisi @${vp.name}` })
      expect(page.url()).toContain('tab=dashboard')
      await card.locator('[data-slot="landing-suggest-choice"][data-tab="monitoring"]').click()
      await expect(card).toHaveCount(0)
      await expect.poll(() => tourPosts.some((b) => b?.checklist?.['landing-suggest'] === true)).toBe(true)
      await expect.poll(() => prefPuts.some((b) => b?.landingTab === 'monitoring'), { timeout: 15_000 }).toBe(true)
      expect(page.url()).toContain('tab=dashboard')   // kullanıcı onaylamadan sayfa değişmez
      await page.locator('[data-slot="toast-action"]').first().click()
      await expect.poll(() => new URL(page.url()).searchParams.get('tab')).toBe('monitoring')
    })

    test('açılış önerisi reddedilince bir daha gösterilmez; izleme sayısı okunamadıysa hiç çıkmaz', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockEmptyCerts(page)
      let tour = { status: 'dismissed', version: 99 }
      let overviewFails = false
      await page.route((u) => new URL(u).pathname.startsWith('/api/'), async (route) => {
        const req = route.request()
        const p = new URL(req.url()).pathname
        if (p === '/api/me/tour' && req.method() !== 'GET') {
          const patch = JSON.parse(req.postData() || '{}')
          tour = { ...tour, ...patch, checklist: { ...(tour.checklist || {}), ...(patch.checklist || {}) } }
          return route.fulfill(json({ success: true, tour }))
        }
        if (p === '/api/me') {
          return route.fulfill(json({
            success: true, username: 'demo', system_role: 'ADMIN', global_admin: true, weekly_reports_visible: true,
            team_id: 1, team_name: 'Takım A', team_ids: [1], team_names: ['Takım A'], tour,
          }))
        }
        if (p === '/api/monitoring/overview' && overviewFails) return route.fulfill(json({ success: false, error: 'okunamadı' }, 500))
        return route.fallback()
      })
      await page.goto('/?tab=dashboard')
      const card = page.locator('[data-slot="landing-suggest"]')
      await expect(card).toBeVisible({ timeout: 30_000 })
      await card.locator('[data-slot="landing-suggest-dismiss"]').click()
      await expect(card).toHaveCount(0)
      await expect.poll(() => tour.checklist?.['landing-suggest']).toBe(true)
      await page.reload()
      await expect(page.locator('[data-slot="dash-empty"]')).toBeVisible({ timeout: 30_000 })
      await page.waitForTimeout(1500)
      await expect(card).toHaveCount(0)
      // Yanıt yok ama izleme sayısı okunamıyor → bilinmeyen, kart yok
      tour = { status: 'dismissed', version: 99 }
      overviewFails = true
      await page.reload()
      await expect(page.locator('[data-slot="dash-empty"]')).toBeVisible({ timeout: 30_000 })
      await page.waitForTimeout(1500)
      await expect(card).toHaveCount(0)
    })

    test('klavyeyle menüden sekme açınca odak sayfa başlığına; fareyle açınca menüde kalır', async ({ page }) => {
      test.skip(vp.width < 1024, 'kenar çubuğu yalnız geniş ekranda sürekli görünür')
      test.setTimeout(90_000)
      await mockApi(page)
      await page.goto('/?tab=dashboard')
      await expect(page.locator(DASH_READY).first()).toBeVisible({ timeout: 30_000 })
      const helpItem = page.locator('[data-tour="nav-tab-help"]')
      await helpItem.focus()
      await page.keyboard.press('Enter')
      const title = page.locator('h1[data-slot="page-title"]')
      await expect(title).toHaveText(/Kılavuz|Guide|Yardım|Help/, { timeout: 30_000 })
      await expect(title).toBeFocused()
      // Fare: odak oynamaz
      const dashItem = page.locator('[data-tour="nav-tab-dashboard"]')
      await dashItem.click()
      await expect(page.locator(DASH_READY).first()).toBeVisible({ timeout: 30_000 })
      await page.waitForTimeout(800)
      expect(await page.evaluate(() => document.activeElement?.getAttribute('data-slot'))).not.toBe('page-title')
    })
  })
}
