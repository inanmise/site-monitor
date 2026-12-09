// Kişiselleştirme (D2, 2026-12-03 — öneri 4, 5, 7). Gerçek uygulama rotası, API mock'lu (yalnız /api/). Telefon (390,
// dokunmatik), tablet (768, dokunmatik) ve dizüstünde (1280):
//   - kullanıcı menüsü → "Tercihlerim" Etkinliklerim'in tercih bölümünü açar, odaklar, `ma_sec` adresten düşer; bölüm
//     taşmaz / kırpmaz / 40 px altı hedef yok; sekme başlığı anahtarı açılınca başlık okunmamış sayıyla başlar;
//     masaüstü bildirimi izin verilmiş tarayıcıda açılır, seviye seçicisi gelir;
//   - "Görünümler" menüsü: "Varsayılan yap" → PUT default:true; sonra derin olmayan geçişte görünüm adrese yazılır;
//     soğuk açılışta (yalnız ?tab=) uygulanır, derin bağlantı kazanır; "Bağlantıyı kopyala" panoya liste adresini koyar.
import { test, expect } from '@playwright/test'
import { mockApi, PREFS } from './support/monitorMocks.js'
import { VIEWPORTS, json, pathIs, checkLayout, settle } from './support/layoutAudit.js'

// Gerçek uzunlukta görünüm adı (kesilmemeli)
const LONG_VIEW = 'Takım A — kritik ödeme ve entegrasyon izlemeleri (gece vardiyası, yalnız çalışmayanlar)'

function prefsDoc(extra = {}) {
  const doc = JSON.parse(JSON.stringify(PREFS))
  doc.savedViews.monitoring = [
    { name: LONG_VIEW, params: { mo_status: 'down' } },
    { name: 'Sorunlu HTTP', params: { mo_type: 'http', mo_status: 'down' } },
  ]
  return { ...doc, ...extra }
}

const iso = (msAgo) => new Date(Date.now() - msAgo).toISOString().slice(0, 19)
const INBOX = [
  { key: 'alert_open:9001', kind: 'alert_open', level: 'CRITICAL', title: 'https://odeme.ic-servisler.example.com yanıt vermiyor',
    at: iso(60_000), started_at: iso(60_000), tab: 'alerthistory', params: { alert: '9001' } },
  { key: 'alert_open:9002', kind: 'alert_open', level: 'HIGH', title: 'raporlama.example.com DNS çözülemiyor',
    at: iso(120_000), started_at: iso(120_000), tab: 'alerthistory', params: { alert: '9002' } },
]

/** mockApi + bildirim kutusu; PUT'lar `puts`'a düşer. mockApi'den SONRA kaydedilir (önce gelir). */
async function setup(page, opts = {}) {
  const puts = []
  page.on('request', (req) => {
    if (req.method() === 'PUT' && new URL(req.url()).pathname === '/api/me/preferences') {
      try { puts.push(JSON.parse(req.postData() || '{}')) } catch { /* yoksay */ }
    }
  })
  await mockApi(page, { role: 'USER', globalAdmin: false, prefs: opts.prefs ?? prefsDoc() })
  await page.route(pathIs('/api/me/inbox'), json({ success: true, data: INBOX }))
  return { puts }
}

async function openUserMenu(page, vp) {
  if (vp.width < 768) await page.locator('[data-sidebar="trigger"]').first().click()
  await page.locator('[data-slot="user-menu-trigger"]').filter({ visible: true }).first().click()
}

const search = (page) => page.evaluate(() => window.location.search)
/** Adresin parametreleri nesne olarak (sayfa paramları yeniden sıralayabilir — sıra karşılaştırılmaz). */
const params = (page) => page.evaluate(() => Object.fromEntries(new URLSearchParams(window.location.search)))

for (const vp of VIEWPORTS) {
  test.describe(`Kişiselleştirme D2 — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('Tercihlerim: menüden açılır, odaklanır; başlık sayısı ve masaüstü bildirimi kartı', async ({ page, context }) => {
      test.setTimeout(120_000)
      await context.grantPermissions(['notifications'])
      // Başsız Chromium izin verilse de Notification.permission'ı 'denied' okur (yerelde ölçüldü) — izin verilmiş
      // tarayıcıyı sahte Notification ile kur (kartın akışı sınanır; gerçek bildirim gösterilmez).
      await page.addInitScript(() => {
        class FakeNotification { constructor(title, opts) { this.title = title; this.opts = opts } close() {} }
        FakeNotification.permission = 'granted'
        FakeNotification.requestPermission = () => Promise.resolve('granted')
        Object.defineProperty(window, 'Notification', { configurable: true, writable: true, value: FakeNotification })
      })
      const { puts } = await setup(page)
      await page.goto('/?tab=dashboard')
      await openUserMenu(page, vp)
      await page.locator('[data-slot="user-menu-prefs"]').filter({ visible: true }).first().click()

      const section = page.locator('[data-slot="my-prefs"]')
      await expect(section).toBeVisible({ timeout: 20_000 })
      await expect(section).toBeFocused({ timeout: 10_000 })
      await expect.poll(() => search(page)).not.toContain('ma_sec')
      expect(await search(page)).toContain('tab=myactivity')
      await expect(section.locator('[data-slot="prefs-appearance"]')).toBeVisible()
      await expect(section.locator('[data-slot="landing-tab-phone"]')).toBeVisible()
      await expect(section.locator('[data-slot="push-prefs"]')).toBeVisible()

      // Sekme başlığı: varsayılan KAPALI (sayı yok); açılınca okunmamış sayıyla başlar
      expect(await page.title()).not.toMatch(/^\(\d+\)/)
      const notify = section.locator('[data-slot="prefs-notify"]')
      const [titleSwitch, deskSwitch] = [notify.getByRole('switch').nth(0), notify.getByRole('switch').nth(1)]
      await expect(titleSwitch).not.toBeChecked()
      await expect(deskSwitch).not.toBeChecked()
      await titleSwitch.click()
      await expect.poll(() => page.title()).toMatch(/^\(2\) /)
      await expect.poll(() => puts.some((p) => p?.local?.['sm.notify.title'] === '1')).toBe(true)

      // Masaüstü bildirimi: izin verilmiş tarayıcıda açılır, seviye seçicisi (varsayılan yalnız kritik) gelir
      await deskSwitch.click()
      await expect(deskSwitch).toBeChecked()
      const perm = notify.locator('[data-slot="prefs-notify-permission"]')
      await expect(perm).toHaveAttribute('data-state', 'granted')
      const level = notify.locator('[data-slot="prefs-notify-level"] select')
      await expect(level).toHaveValue('CRITICAL')
      await level.selectOption('HIGH')
      await expect.poll(() => page.evaluate(() => JSON.parse(localStorage.getItem('sm.notify.desktop') || 'null')))
        .toEqual({ on: true, minLevel: 'HIGH' })

      await checkLayout(page, `my-prefs@${vp.name}`, '[data-slot="my-prefs"]')
      await page.screenshot({ path: `test-results/personalisation-d2-prefs-${vp.name}.png` })
    })

    test('Görünümler: varsayılan yap, derin olmayan geçişte uygulanır; derin bağlantı kazanır; bağlantıyı kopyala', async ({ page, context }) => {
      test.setTimeout(150_000)
      await context.grantPermissions(['clipboard-read', 'clipboard-write'])
      const { puts } = await setup(page)
      await page.goto('/?tab=monitoring&mo_type=dns')

      const trigger = page.locator('[data-slot="saved-views-trigger"]').filter({ visible: true }).first()
      await expect(trigger).toBeVisible({ timeout: 20_000 })
      await trigger.click()
      const menu = page.locator('[data-slot="saved-views-menu"]')
      await expect(menu).toBeVisible()
      await expect(menu.locator('[data-slot="saved-view"]').filter({ hasText: LONG_VIEW })).toBeVisible()
      await checkLayout(page, `views-menu@${vp.name}`, '[data-slot="saved-views-menu"]')

      // "Varsayılan yap" → uzun adlı görünüm
      await menu.locator('[data-slot="saved-views-default"]').click()
      const option = page.locator('[data-slot="saved-view-default-option"]').filter({ hasText: LONG_VIEW })
      await expect(option).toBeVisible()
      await option.click()
      await expect.poll(() => puts.some((p) => p?.savedViews?.monitoring?.some((v) => v.name === LONG_VIEW && v.default === true)),
        { timeout: 10_000 }).toBe(true)

      // Derin olmayan geçiş: Pano → İzleme Panosu → varsayılan görünüm adrese yazılır
      await page.evaluate(() => window.dispatchEvent(new CustomEvent('sm:navigate', { detail: { tab: 'dashboard' } })))
      await expect.poll(() => search(page)).toContain('tab=dashboard')
      await page.evaluate(() => window.dispatchEvent(new CustomEvent('sm:navigate', { detail: { tab: 'monitoring' } })))
      await expect.poll(() => params(page)).toMatchObject({ tab: 'monitoring', mo_status: 'down' })

      // "Bağlantıyı kopyala" → Şu anki görünüm: panoda liste adresi
      await page.locator('[data-slot="saved-views-trigger"]').filter({ visible: true }).first().click()
      await page.locator('[data-slot="saved-views-copy-link"]').click()
      await page.locator('[data-slot="saved-view-link"][data-link="current"]').click()
      await expect.poll(async () => {
        const text = await page.evaluate(() => navigator.clipboard.readText())
        try { return Object.fromEntries(new URL(text).searchParams) } catch { return text }
      }, { timeout: 10_000 }).toMatchObject({ tab: 'monitoring', mo_status: 'down' })
      await expect(page.locator('[data-sonner-toast]').filter({ hasText: /Link copied/ })).toBeVisible()
      await page.screenshot({ path: `test-results/personalisation-d2-views-${vp.name}.png` })
    })

    test('Varsayılan görünüm soğuk açılışta yalnız ?tab= iken uygulanır; paylaşılan bağlantı aynen kalır', async ({ page }) => {
      test.setTimeout(90_000)
      const doc = prefsDoc()
      doc.savedViews.monitoring[1].default = true
      await setup(page, { prefs: doc })
      await page.goto('/?tab=monitoring')
      await expect.poll(() => params(page), { timeout: 20_000 }).toMatchObject({ tab: 'monitoring', mo_type: 'http', mo_status: 'down' })
      await page.goto('/?tab=monitoring&mo_type=dns')
      await expect(page.locator('[data-slot="saved-views-trigger"]').filter({ visible: true }).first()).toBeVisible({ timeout: 20_000 })
      await settle(page)
      await page.waitForTimeout(500)
      const p = await params(page)
      expect(p).toMatchObject({ tab: 'monitoring', mo_type: 'dns' })
      expect(p.mo_status).toBeUndefined()
    })
  })
}
