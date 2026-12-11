import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { CERTS, PERMS, mockCertApi } from './support/certMocks.js'

// 2026-12-11 (kuantum geçişi paket C — kart etiketi + süzgeç): Pano kartında kuantum hazırlık rozeti (yalnız karar
// verilmiş seviyede), dokununca seviye + nedenler açılır ve ekrana sığar; Tüm Sertifikalar'da "Kuantum hazırlığı"
// sütunu ve `c_pq` süzgeci (sunucuya `filter_pqc`). Telefon 390 ve tablet 768 GERÇEK dokunmatik, masaüstü 1280:
// yatay taşma yok, kırpılma yok, dokunma hedefleri ≥ 40 px.
const iso = (msAgo = 0) => new Date(Date.now() - msAgo).toISOString().slice(0, 19)
const LONG = 'kurumsal-musteri-portali-ve-odeme-yonlendirme-servisi.example.com'
const ROWS = CERTS.map((c, i) => {
  if (i === 0) return { ...c, domain: LONG, pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA', 'LEAF_P256'] }
  if (i === 1) return { ...c, pqc_level: 'RISK', pqc_reasons: ['NO_TLS13'] }
  if (i === 2) return { ...c, pqc_level: 'UNKNOWN', pqc_reasons: ['KEX_UNMEASURED'] }
  return { ...c, pqc_level: 'READY' }
})
const FACETS = { all: ROWS.length, levels: { valid: ROWS.length }, windows: {}, teams: [], no_team: ROWS.length, insecure: 0,
  tiers: {}, nonstd_port: 0, trust: {}, grades: {},
  pqc: { CRITICAL: 1, RISK: 1, PARTIAL: 0, READY: ROWS.length - 3, UNKNOWN: 1, NOT_APPLICABLE: 0 } }
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]

async function mockPqc(page, listCalls) {
  await page.route((u) => new URL(u).pathname === '/api/certificates', (route) => route.fulfill({
    status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: ROWS, timestamp: iso() }),
  }))
  await page.route((u) => new URL(u).pathname === '/api/certificates/list', (route) => {
    const q = Object.fromEntries(new URL(route.request().url()).searchParams)
    listCalls.push(q)
    const data = q.filter_pqc ? ROWS.filter((r) => r.pqc_level === q.filter_pqc) : ROWS
    return route.fulfill({
      status: 200, contentType: 'application/json', body: JSON.stringify({
        success: true, data, facets: FACETS, shared: {}, scope: 'mine', visible_to_all: false,
        pagination: { current_page: 1, per_page: 25, total: data.length, total_pages: 1 }, timestamp: iso(),
      }),
    })
  })
}

async function noPageOverflow(page) {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
  expect(overflow, 'yatay taşma').toBeLessThanOrEqual(1)
}

async function fitsViewport(locator, vp) {
  const box = await locator.boundingBox()
  expect(box.x).toBeGreaterThanOrEqual(-1)
  expect(box.x + box.width).toBeLessThanOrEqual(vp.width + 1)
}

/** Kırpılmış metin: kutusundan geniş / taşan öğe (yalnız ekran okuyucu metni hariç). */
async function clipped(locator) {
  return locator.evaluate((root) => [...root.querySelectorAll('*')]
    .filter((el) => !el.closest('.sr-only') && el.children.length === 0 && el.textContent.trim())
    .filter((el) => el.scrollWidth - el.clientWidth > 1)
    .map((el) => el.textContent.trim().slice(0, 60)))
}

for (const vp of VIEWPORTS) {
  test.describe(`kuantum etiketi (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('kart rozeti + açıklama; bilinmeyen kartta çizilmez', async ({ page }) => {
      test.setTimeout(120_000)
      const calls = []
      await mockApi(page, { perms: PERMS })
      await mockCertApi(page)
      await mockPqc(page, calls)
      await page.goto('/?tab=dashboard')
      const grid = page.locator('[data-slot="cert-grid"]')
      const card = grid.locator(`[data-slot="card"][data-domain="${LONG}"]`)
      await expect(card).toBeVisible({ timeout: 20_000 })

      const trigger = card.locator('[data-slot="pqc-trigger"]')
      await expect(trigger.locator('[data-slot="pqc-badge"]')).toHaveAttribute('data-level', 'CRITICAL')
      await expect(grid.locator(`[data-slot="card"][data-domain="${ROWS[2].domain}"] [data-slot="pqc-badge"]`)).toHaveCount(0)
      await expect(grid.locator(`[data-slot="card"][data-domain="${ROWS[1].domain}"] [data-slot="pqc-badge"]`)).toHaveAttribute('data-level', 'RISK')
      if (vp.touch) expect((await trigger.boundingBox()).height).toBeGreaterThanOrEqual(39)
      await noPageOverflow(page)

      await trigger.click()
      const detail = page.locator('[data-slot="pqc-detail"]')
      await expect(detail).toBeVisible()
      await expect(detail.locator('[data-slot="pqc-reason"]')).toHaveCount(2)
      // Pencere açılmadı (rozet tıklaması dışarı taşmaz)
      await expect(page.locator('[data-slot="cert-modal-title"]')).toHaveCount(0)
      await expect.poll(async () => {
        const b = await detail.boundingBox()
        return b.x >= -1 && b.x + b.width <= vp.width + 1
      }).toBe(true)
      await fitsViewport(detail, vp)
      expect(await clipped(detail), 'kırpılan metin').toEqual([])
      const open = detail.locator('[data-slot="pqc-open"]')
      if (vp.touch) await expect.poll(async () => (await open.boundingBox()).height).toBeGreaterThanOrEqual(39)
      await noPageOverflow(page)
      await page.screenshot({ path: `test-results/pqc-card-${vp.name}.png` })
    })

    test('Tüm Sertifikalar: sütun + c_pq süzgeci', async ({ page }) => {
      test.setTimeout(120_000)
      const calls = []
      await mockApi(page, { perms: PERMS })
      await mockCertApi(page)
      await mockPqc(page, calls)
      await page.addInitScript(() => localStorage.setItem('certtable-view', JSON.stringify({ cols: ['domain', 'status', 'pqc'] })))
      await page.goto('/?tab=all&c_pq=CRITICAL')
      await expect.poll(() => calls.some((q) => q.filter_pqc === 'CRITICAL'), { timeout: 20_000 }).toBe(true)
      await expect(page.getByText('Quantum: Critical').first()).toBeVisible()
      const badge = page.locator('[data-slot="cert-table"] [data-slot="pqc-badge"]').first()
      await expect(badge).toHaveAttribute('data-level', 'CRITICAL')
      if (vp.touch) {
        const trig = page.locator('[data-slot="cert-table"] [data-slot="pqc-trigger"]').first()
        expect((await trig.boundingBox()).height).toBeGreaterThanOrEqual(39)
      }
      await noPageOverflow(page)
      await page.screenshot({ path: `test-results/pqc-table-${vp.name}.png` })
    })
  })
}
