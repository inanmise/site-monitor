import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, pqcOverview } from './support/pqcMocks.js'
import fs from 'node:fs'

// 2026-12-12 (kuantum geçişi paket F3 — rapor): CBOM (CycloneDX 1.6 JSON) indirmesi, tek sayfalık yönetici sunumu PDF'i
// ve Chrome kök katalog tazeliği notu. Telefon 390 ve tablet 768 GERÇEK dokunmatik, masaüstü 1280: yatay taşma yok,
// menü öğeleri ≥ 40 px (dokunmatik), gerçek indirme dosyası denetlenir (JSON ayrıştırılır, PDF imzası + tek sayfa).
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]

const FRESH = { version: 45, retrieved: '2026-12-11', stale_after_days: 90, age_days: 1, stale: false }
const STALE = { version: 45, retrieved: '2026-08-01', stale_after_days: 90, age_days: 133, stale: true }

const CBOM = {
  bomFormat: 'CycloneDX', specVersion: '1.6', serialNumber: 'urn:uuid:0b6d4f6e-3a52-4b0f-9b1a-2d6c4c1f7d10', version: 1,
  metadata: { timestamp: '2026-12-12T08:00:00Z', properties: [{ name: 'sitemonitor:truncated', value: 'false' }] },
  components: [
    { type: 'cryptographic-asset', 'bom-ref': 'crypto/algorithm/ecdsa-p256', name: 'ECDSA P-256',
      cryptoProperties: { assetType: 'algorithm', algorithmProperties: { primitive: 'signature' } } },
    { type: 'cryptographic-asset', 'bom-ref': 'crypto/certificate/odeme.example.com:443', name: 'odeme.example.com:443',
      cryptoProperties: { assetType: 'certificate', certificateProperties: { subjectName: 'CN=odeme.example.com' } } },
  ],
  dependencies: [],
}

async function noPageOverflow(page) {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
  expect(overflow, 'yatay taşma').toBeLessThanOrEqual(1)
}

async function mockCbom(page, { status = 200, calls = null } = {}) {
  await page.route((u) => new URL(u).pathname === '/api/pqc/cbom', (route) => {
    if (calls) calls.push(Object.fromEntries(new URL(route.request().url()).searchParams))
    if (status !== 200) {
      return route.fulfill({ status, contentType: 'application/json',
        body: JSON.stringify({ success: false, code: status === 404 ? 'NOT_FOUND' : 'RATE_LIMITED', error: 'x' }),
        headers: status === 429 ? { 'Retry-After': '30' } : {} })
    }
    return route.fulfill({ status: 200, contentType: 'application/vnd.cyclonedx+json', body: JSON.stringify(CBOM, null, 2),
      headers: { 'Content-Disposition': 'attachment; filename="sitemonitor-cbom-20261212-1100.cdx.json"',
        'Cache-Control': 'no-store', 'X-Export-Truncated': 'false', 'X-Cbom-Certificates': '2' } })
  })
}

async function openMenu(page, vp) {
  await page.locator('[data-slot="pqp-export"]').click()
  const items = page.locator('[role="menuitem"][data-format]')
  await expect(items).toHaveCount(4)
  if (vp.touch) {
    // Menü açılış animasyonu (zoom-in 95 %) bitmeden ölçmek yüksekliği ~38,7 px okur
    await page.waitForFunction(() => document.getAnimations().every((a) => a.playState !== 'running'), null, { timeout: 5_000 })
    const small = await items.evaluateAll((els) => els.map((e) => ({ f: e.dataset.format, h: e.getBoundingClientRect().height }))
      .filter((x) => x.h < 39))
    expect(small, 'küçük menü öğeleri').toEqual([])
  }
}

async function download(page, fmt) {
  const [dl] = await Promise.all([
    page.waitForEvent('download', { timeout: 60_000 }).catch(async (e) => {
      const notes = await page.locator('[data-sonner-toast], [role="status"], [role="alert"]').allInnerTexts().catch(() => [])
      throw new Error(`${fmt} indirmesi başlamadı — iletiler=${JSON.stringify(notes)}: ${e.message}`)
    }),
    page.locator(`[role="menuitem"][data-format="${fmt}"]`).click(),
  ])
  return dl
}

for (const vp of VIEWPORTS) {
  test.describe(`kuantum raporu F3 (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('CBOM ve yönetici sunumu iner; taze katalog notu sessiz', async ({ page }) => {
      test.setTimeout(150_000)
      const calls = []
      await mockApi(page)
      await mockPqc(page, { data: pqcOverview({ catalog: FRESH }) })
      await mockCbom(page, { calls })
      await page.goto('/?tab=quantum')
      const root = page.locator('[data-slot="pqp-page"][data-state="ok"]')
      await expect(root).toBeVisible({ timeout: 20_000 })
      const note = page.locator('[data-slot="pqp-catalog"]')
      await expect(note).toHaveAttribute('data-stale', 'false')
      await noPageOverflow(page)

      await openMenu(page, vp)
      const cbom = await download(page, 'cbom')
      expect(cbom.suggestedFilename()).toBe('sitemonitor-cbom-20261212-1100.cdx.json')
      const json = JSON.parse(fs.readFileSync(await cbom.path(), 'utf8'))
      expect(json.bomFormat).toBe('CycloneDX')
      expect(json.specVersion).toBe('1.6')
      expect(json.serialNumber).toMatch(/^urn:uuid:/)
      expect(calls).toEqual([{}])
      await expect(page.getByText('CBOM downloaded: 2 certificates.')).toBeVisible()

      // Aynı menü bir sayfada ikinci kez Linux CI'da indirmeyi kaçırabiliyor: sunum temiz sayfada
      await page.reload()
      await expect(root).toBeVisible({ timeout: 20_000 })
      await openMenu(page, vp)
      const pdf = await download(page, 'presentation')
      expect(pdf.suggestedFilename()).toMatch(/quantum-executive.*\.pdf$/)
      const buf = fs.readFileSync(await pdf.path())
      expect(buf.subarray(0, 4).toString('latin1')).toBe('%PDF')
      const pages = (buf.toString('latin1').match(/\/Type\s*\/Page[^s]/g) || []).length
      expect(pages, 'tek sayfa').toBe(1)
      await page.screenshot({ path: `test-results/pqc-report-${vp.name}.png`, fullPage: true })
    })

    test('bayat katalog uyarısı betiği adlandırır; eski sunucu CBOM yok der', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockPqc(page, { data: pqcOverview({ catalog: STALE }) })
      await mockCbom(page, { status: 404 })
      await page.goto('/?tab=quantum')
      const note = page.locator('[data-slot="pqp-catalog"]')
      await expect(note).toHaveAttribute('data-stale', 'true', { timeout: 20_000 })
      await expect(note).toContainText('scripts/refresh-chrome-root-store.sh')
      await noPageOverflow(page)
      const over = await note.evaluate((el) => el.scrollWidth - el.clientWidth)
      expect(over, 'not kutusu taşmaz').toBeLessThanOrEqual(1)

      await openMenu(page, vp)
      await page.locator('[role="menuitem"][data-format="cbom"]').click()
      await expect(page.getByText(/does not support the CBOM export yet/).first()).toBeVisible({ timeout: 20_000 })
    })
  })
}
