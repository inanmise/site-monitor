import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, pqcOverview, PQC_TEAM_LONG, PQC_LONG_DOMAIN } from './support/pqcMocks.js'

// 2026-12-12 (kuantum geçişi paket G2): Tedarikçi takibi ve Eski istemci uyumluluğu görünümleri. Telefon 390 ve tablet
// 768 GERÇEK dokunmatik, masaüstü 1280: yatay taşma yok, kırpılma yok, dokunma hedefleri ≥ 40 px, uzun gerçekçi tedarikçi
// adı sarar; liste / katalog tablosu geniş kapsayıcıda, daha darda kart. Düzenleme yalnız değişen alanı gönderir, 409
// bandı, mektup penceresi. API taklit edilir.
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]

const LONG_VENDOR = 'Uluslararası Ödeme Altyapı ve Bilgi Teknolojileri Danışmanlık Hizmetleri Anonim Şirketi (İstanbul Bölge Müdürlüğü)'

function vendorItems() {
  return [
    { inventory_id: 11, domain: PQC_LONG_DOMAIN, port: 443, team_id: 5, team_name: PQC_TEAM_LONG, level: 'CRITICAL',
      reasons: ['CHROME_P256_CA', 'NO_PQ_KEX', 'LARGE_HELLO_DROPPED'], active_issue: true, can_edit: true,
      issuer_cn: 'Kurumsal Sertifika Otoritesi Genel Amaçlı Ara CA G2', pq_hello_compat: 'FAILED',
      request: { status: 'CONTACTED', vendor_name: LONG_VENDOR, vendor_contact: 'Ayşe Demir (Hesap Yöneticisi) <ayse.demir@tedarikci-odeme.example.net>',
        last_contact_date: '2026-12-01', expected_date: '2026-12-10', note: 'Sözleşme yenileme görüşmesinde kuantum geçişi planı istendi',
        version: 3, updated_by_name: 'Mehmet Demir (Dijital Kanallar / Uzman)', updated_at: '2026-12-01T10:00:00Z' } },
    { inventory_id: 12, domain: 'tedarikci-odeme.example.net', port: 8443, team_id: 5, team_name: PQC_TEAM_LONG, level: 'RISK',
      reasons: ['NO_TLS13'], active_issue: true, can_edit: true, request: null },
    { inventory_id: 13, domain: 'hazir.example.org', port: 443, team_id: 5, team_name: PQC_TEAM_LONG, level: 'READY',
      reasons: [], active_issue: false, can_edit: false,
      request: { status: 'DONE', vendor_name: 'Hazır Yazılım', vendor_contact: null, last_contact_date: '2026-11-20',
        expected_date: null, note: null, version: 1, updated_by_name: 'Ayşe Yılmaz' } },
  ]
}

async function mockVendors(page, { puts = [], putStatus = 200 } = {}) {
  await page.route((u) => new URL(u).pathname === '/api/pqc/vendors', (route) =>
    route.fulfill({ json: { success: true, data: { items: vendorItems(), today: '2026-12-12', scope: 'mine', visible_to_all: false,
      external_total: 3, truncated: false, statuses: [], deadline: '2027-03-15' } } }))
  await page.route((u) => /^\/api\/pqc\/vendors\/\d+$/.test(new URL(u).pathname), (route) => {
    puts.push(JSON.parse(route.request().postData() || '{}'))
    if (putStatus === 409) {
      return route.fulfill({ status: 409, json: { success: false, code: 'CONCURRENT_MODIFICATION', error: 'conflict',
        current_version: 4, updated_by: 'Mehmet Demir (Dijital Kanallar / Uzman)', updated_at: '2026-12-12T08:00:00Z' } })
    }
    return route.fulfill({ json: { success: true, data: { request: {}, changed: true } } })
  })
}

async function noPageOverflow(page) {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
  expect(overflow, 'yatay taşma').toBeLessThanOrEqual(1)
}

async function clipped(locator) {
  return locator.evaluate((root) => [...root.querySelectorAll('*')]
    .filter((el) => !el.closest('.sr-only') && el.children.length === 0 && el.textContent.trim())
    .filter((el) => el.scrollWidth - el.clientWidth > 1)
    .map((el) => el.textContent.trim().slice(0, 60)))
}

async function smallTargets(root) {
  return root.evaluate((r) => [...r.querySelectorAll('button, a[href], [data-slot="toggle-group-item"], select, input:not([type="hidden"]):not([type="file"]), textarea')]
    .filter((b) => b.offsetParent !== null && b.getAttribute('aria-hidden') !== 'true')
    .map((b) => {
      const rect = b.getBoundingClientRect()
      const after = getComputedStyle(b, '::after')
      const extra = after && after.content !== 'none' && after.position === 'absolute'
        ? Math.max(rect.height, parseFloat(after.height) || 0) : rect.height
      return { t: (b.getAttribute('aria-label') || b.textContent || b.getAttribute('data-slot') || '').trim().slice(0, 40), h: extra }
    })
    .filter((x) => x.h < 39))
}

async function insideViewport(page, locator) {
  const box = await locator.boundingBox()
  const vw = page.viewportSize().width
  expect(box.x, 'sol kenar').toBeGreaterThanOrEqual(-1)
  expect(box.x + box.width, 'sağ kenar').toBeLessThanOrEqual(vw + 1)
}

for (const vp of VIEWPORTS) {
  test.describe(`kuantum tedarikçi takibi ve istemci uyumluluğu (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('tedarikçi takibi: liste, düzenleme (yalnız değişen alan), 409 bandı, mektup sığar', async ({ page }) => {
      test.setTimeout(120_000)
      const puts = []
      await mockApi(page)
      await mockPqc(page)
      await mockVendors(page, { puts })
      await page.goto('/?tab=quantum&pqp_view=vendors')
      const root = page.locator('[data-slot="pqv-page"][data-state="ok"]')
      await expect(root).toBeVisible({ timeout: 20_000 })
      await expect(root.getByText(LONG_VENDOR)).toBeVisible()
      await expect(root.locator('[data-slot="pqv-tile"][data-key="overdue"]')).toContainText('1')
      await expect(root.locator('[data-slot="pqv-tile"][data-key="resolved"]')).toContainText('1')
      await expect(root.locator('[data-slot="pqv-overdue"]')).toHaveCount(1)
      const layout = vp.width >= 1280 ? 'pqv-table' : 'pqv-cards'
      await expect(page.locator(`[data-slot="${layout}"]`)).toBeVisible()
      await noPageOverflow(page)
      expect(await clipped(root), 'kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(root), 'küçük dokunma hedefleri').toEqual([])
      await page.screenshot({ path: `test-results/pqc-vendors-${vp.name}.png`, fullPage: true })

      // Düzenleme: yalnız durum değişti → gövde yalnız status + version.
      await root.locator('[data-slot="pqv-edit"]').first().click()
      const dlg = page.getByRole('dialog')
      await expect(dlg).toBeVisible()
      await insideViewport(page, dlg)
      if (vp.touch) expect(await smallTargets(dlg), 'pencere dokunma hedefleri').toEqual([])
      await dlg.locator('[data-slot="pqv-f-status"]').selectOption('PLANNED')
      await dlg.locator('[data-slot="pqv-save"]').click()
      await expect(dlg).toBeHidden()
      expect(puts).toEqual([{ status: 'PLANNED', version: 3 }])

      // Mektup penceresi: uzun ad ve adres sarar, mailto bağlantısı var.
      await root.locator('[data-slot="pqv-letter"]').first().click()
      const letter = page.getByRole('dialog')
      await expect(letter.locator('[data-slot="pqv-letter-text"]')).toHaveValue(new RegExp(PQC_LONG_DOMAIN.replace(/\./g, '\\.')))
      await expect(letter.locator('[data-slot="pqv-mailto"]')).toHaveAttribute('href', /^mailto:ayse\.demir%40/)
      await insideViewport(page, letter)
      expect(await clipped(letter), 'mektup kırpılma').toEqual([])
      if (vp.touch) expect(await smallTargets(letter), 'mektup dokunma hedefleri').toEqual([])
      await noPageOverflow(page)
    })

    test('tedarikçi takibi: 409 çakışma bandı kimin değiştirdiğini söyler, sığar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockPqc(page)
      await mockVendors(page, { putStatus: 409 })
      await page.goto('/?tab=quantum&pqp_view=vendors')
      const root = page.locator('[data-slot="pqv-page"][data-state="ok"]')
      await expect(root).toBeVisible({ timeout: 20_000 })
      await root.locator('[data-slot="pqv-edit"]').first().click()
      const dlg = page.getByRole('dialog')
      await dlg.locator('[data-slot="pqv-f-note"]').fill('Tedarikçi Ocak sonunda yeni zincir kuracağını bildirdi')
      await dlg.locator('[data-slot="pqv-save"]').click()
      const band = dlg.locator('[data-slot="pqv-conflict"]')
      await expect(band).toContainText('Mehmet Demir (Dijital Kanallar / Uzman)')
      await expect(dlg.locator('[data-slot="pqv-save"]')).toBeDisabled()
      expect(await clipped(dlg), 'pencere kırpılma').toEqual([])
      if (vp.touch) expect(await smallTargets(dlg), 'pencere dokunma hedefleri').toEqual([])
      await noPageOverflow(page)
    })

    test('eski istemci uyumluluğu: etki, katalog, arama sığar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockPqc(page, { data: pqcOverview({ hello_compat: { ok: 12, failed: 2, unknown: 3, not_asked: 1,
        failed_domains: [
          { domain: PQC_LONG_DOMAIN, port: 443, team_name: PQC_TEAM_LONG, level: 'RISK' },
          { domain: 'tedarikci-odeme.example.net', port: 8443, team_name: PQC_TEAM_LONG, level: 'CRITICAL' },
        ], failed_more: 0 } }) })
      await page.goto('/?tab=quantum&pqp_view=compat')
      const root = page.locator('[data-slot="pqcc-page"]')
      await expect(root.locator('[data-slot="pqcc-impact-card"][data-state="ok"]')).toBeVisible({ timeout: 20_000 })
      await expect(root.locator('[data-slot="pqcc-impact-domain"]')).toHaveCount(2)
      await expect(root.locator('[data-slot="pqcc-compiled"]')).toBeVisible()
      const layout = vp.width >= 1280 ? 'pqcc-table' : 'pqcc-cards'
      await expect(page.locator(`[data-slot="${layout}"]`)).toBeVisible()
      const before = await root.locator(`[data-slot="${vp.width >= 1280 ? 'pqcc-row' : 'pqcc-card'}"]`).count()
      expect(before).toBeGreaterThanOrEqual(10)
      await noPageOverflow(page)
      expect(await clipped(root), 'kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(root), 'küçük dokunma hedefleri').toEqual([])
      await page.screenshot({ path: `test-results/pqc-compat-${vp.name}.png`, fullPage: true })
      await root.locator('[data-slot="pqcc-search"]').fill('güvenlik duvarı')
      await expect(root.locator(`[data-slot="${vp.width >= 1280 ? 'pqcc-row' : 'pqcc-card'}"]`)).not.toHaveCount(before)
    })
  })
}
