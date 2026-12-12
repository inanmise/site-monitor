import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, PQC_LONG_DOMAIN } from './support/pqcMocks.js'
import { CERT_DOMAINS, PERMS, mockCertApi, previewFor } from './support/certMocks.js'

// 2026-12-12 (kuantum geçişi paket F1 — "nasıl düzeltilir"): Kuantum Geçişi sayfasının eylem listesinden ve sertifika
// penceresinin SSL sekmesindeki "Kuantum geçişi" bölümünden açılan düzeltme rehberi (adımlar, sunucu yapılandırma
// örnekleri, CA geçiş rehberi). Telefon 390 ve tablet 768 GERÇEK dokunmatik, masaüstü 1280: yatay taşma yok, kırpılan
// metin yok, dokunma hedefleri ≥ 40 px. jsdom yerleşim hesaplamaz → gerçek tarayıcı.
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]

async function noPageOverflow(page) {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
  expect(overflow, 'yatay taşma').toBeLessThanOrEqual(1)
}

/** Kırpılmış metin: kutusundan geniş / taşan yaprak öğe (ekran okuyucu metni ve kaydırılabilir kod blokları hariç). */
async function clipped(locator) {
  return locator.evaluate((root) => [...root.querySelectorAll('*')]
    .filter((el) => !el.closest('.sr-only') && el.children.length === 0 && el.textContent.trim())
    .filter((el) => el.scrollWidth - el.clientWidth > 1)
    .map((el) => el.textContent.trim().slice(0, 60)))
}

async function smallTargets(locator) {
  return locator.evaluate((r) => [...r.querySelectorAll('button, [role="tab"]')]
    .filter((b) => b.offsetParent !== null)
    .map((b) => ({ t: (b.getAttribute('aria-label') || b.textContent || '').trim().slice(0, 40), h: b.getBoundingClientRect().height, w: b.getBoundingClientRect().width }))
    .filter((x) => x.h < 39 || x.w < 39))
}

/** Açık rehberi denetler: üç sekme gezilir, her birinde taşma / kırpma / dokunma hedefi denetlenir. */
async function walkGuide(page, vp, { tabs }) {
  const title = page.locator('[data-slot="pqc-fix-dialog"]')
  await expect(title).toBeVisible({ timeout: 20_000 })
  const guide = page.locator('[data-slot="pqc-fix-guide"]')
  await expect(guide).toBeVisible({ timeout: 20_000 })
  const box = page.locator('[data-slot="dialog-content"]').last()
  const triggers = guide.locator('[data-slot="pqc-fix-tab"]')
  await expect(triggers).toHaveCount(tabs)
  for (let i = 0; i < tabs; i++) {
    await triggers.nth(i).click()
    await expect(triggers.nth(i)).toHaveAttribute('data-state', 'active')
    await noPageOverflow(page)
    const bodyOverflow = await box.evaluate((el) => el.scrollWidth - el.clientWidth)
    expect(bodyOverflow, `pencere yatay taşıyor (sekme ${i})`).toBeLessThanOrEqual(1)
    expect(await clipped(guide), `kırpılan metin (sekme ${i})`).toEqual([])
    if (vp.touch) expect(await smallTargets(box), `küçük dokunma hedefleri (sekme ${i})`).toEqual([])
  }
}

for (const vp of VIEWPORTS) {
  test.describe(`kuantum geçişi düzeltme rehberi (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('Kuantum Geçişi sayfasındaki eylem satırından açılır; yapılandırma ve CA sekmeleri sığar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockPqc(page)
      await page.goto('/?tab=quantum')
      await expect(page.locator('[data-slot="pqp-page"][data-state="ok"]')).toBeVisible({ timeout: 20_000 })
      const fix = page.locator('[data-slot="pqp-action-fix"]')
      await expect(fix.first()).toBeVisible()
      if (vp.touch) {
        const h = await fix.first().evaluate((b) => b.getBoundingClientRect().height)
        expect(h).toBeGreaterThanOrEqual(39)
      }
      await page.getByRole('button', { name: `${PQC_LONG_DOMAIN} — how to fix` }).click()
      await expect(page.locator('[data-slot="pqc-fix-dialog"]')).toContainText(PQC_LONG_DOMAIN)
      await walkGuide(page, vp, { tabs: 3 })

      // Yapılandırma sekmesi: nginx kodu + kopyala düğmesi; IIS'te komut yok, üretici belgesine yönlendirir
      await page.locator('[data-slot="pqc-fix-tab"]').nth(1).click()
      await expect(page.locator('[data-slot="pqc-fix-code"]').first()).toContainText('X25519MLKEM768')
      await page.locator('[data-slot="pqc-fix-server"]').getByText('Microsoft IIS', { exact: true }).click()
      await expect(page.locator('[data-slot="pqc-fix-part"][data-part="pq"] [data-slot="pqc-fix-nocode"]')).toBeVisible()
      await expect(page.locator('[data-slot="pqc-fix-part"][data-part="pq"] [data-slot="pqc-fix-vendor"]')).toBeVisible()
      await noPageOverflow(page)
      if (vp.touch) expect(await smallTargets(page.locator('[data-slot="dialog-content"]').last())).toEqual([])
      await page.screenshot({ path: `test-results/pqc-fix-page-${vp.name}.png`, fullPage: true })
    })

    test('sertifika penceresinin SSL sekmesindeki bölümden açılır', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page, { perms: PERMS })
      await mockCertApi(page)
      // Sonradan eklenen rota önce denenir: sağlıklı alan adının önizlemesine kuantum alanları eklenir
      await page.route((u) => new URL(u).pathname === `/api/check-preview/${CERT_DOMAINS.healthy}`, async (route) => {
        const data = {
          ...previewFor(CERT_DOMAINS.healthy),
          pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA', 'NO_PQ_KEX'],
          chrome_p256_ca: 'AFFECTED', chrome_p256_ca_link: 'INTERMEDIATE',
          chrome_p256_ca_subjects: ['CN=Kurumsal Örnek ECC Ara Sertifika Yetkilisi 2026 (Test / Operasyon Birimi),O=Example Trust Ltd'],
          tls13_supported: true, pq_kex_group: 'x25519',
        }
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data }) })
      })
      await page.goto('/?tab=dashboard')
      await page.locator(`[data-slot="card"][data-domain="${CERT_DOMAINS.healthy}"] [data-cert-open]`).first().click({ timeout: 20_000 })
      const modal = page.locator('[data-slot="dialog-content"]').first()
      const section = modal.locator('[data-slot="pqc-cert-section"]')
      await expect(section).toBeVisible({ timeout: 20_000 })
      await expect(section).toHaveAttribute('data-level', 'CRITICAL')
      await expect(section.locator('[data-slot="pqc-cert-ring"]')).toBeVisible()
      await expect(section.locator('[data-slot="pqc-cert-reason"]')).toHaveCount(2)
      await expect(section.locator('[data-slot="pqc-cert-deadline"]')).toBeVisible()
      await noPageOverflow(page)
      expect(await clipped(section), 'bölümde kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(section), 'bölümde küçük dokunma hedefleri').toEqual([])
      const overflow = await modal.evaluate((el) => {
        const body = el.querySelector('[data-slot="ssl-panel"]')
        return body ? body.scrollWidth - body.clientWidth : 0
      })
      expect(overflow, 'SSL paneli yatay taşıyor').toBeLessThanOrEqual(1)

      await section.locator('[data-slot="pqc-cert-open"][data-tab="ca"]').click()
      await walkGuide(page, vp, { tabs: 3 })
      await page.locator('[data-slot="pqc-fix-tab"]').nth(2).click()
      await expect(page.locator('[data-slot="pqc-fix-ca"]')).toHaveAttribute('data-matched', 'false')
      await page.screenshot({ path: `test-results/pqc-fix-cert-${vp.name}.png`, fullPage: true })
    })
  })
}
