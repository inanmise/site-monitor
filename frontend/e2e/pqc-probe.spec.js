import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, pqcOverview } from './support/pqcMocks.js'
import { CERT_DOMAINS, PERMS, mockCertApi, previewFor } from './support/certMocks.js'

// 2026-12-12 (kuantum geçişi paket F4 — sonda): Kuantum Geçişi sayfasındaki özel PKI envanteri (gerçek uzunlukta CA /
// takım / alan adı), büyük ClientHello nedeni ve STARTTLS ucunun SSL sekmesindeki bağlantı hatası kartı (açıklama +
// kuantum satırları). Telefon 390 ve tablet 768 GERÇEK dokunmatik, masaüstü 1280: yatay taşma yok, kırpılan metin yok,
// dokunma hedefleri ≥ 40 px. jsdom yerleşim hesaplamaz → gerçek tarayıcı.
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]

const LONG_CA = 'Kurum İçi Uzun Adlı Veren Sertifika Otoritesi – Bölge Müdürlükleri ve Şube Ağı Ortak Alt CA 2024 (Test / Operasyon)'
const LONG_TEAM = 'Bilgi Teknolojileri Altyapı ve Ağ Güvenliği Operasyon Müdürlüğü (Kurumsal PKI Hizmetleri Birimi)'
const LONG_DOMAIN = 'iç-hizmet-ödeme-mutabakat-servis-geçidi-yedek-düğüm-03.kurum-ici-uzun-alan-adi.corp.example.test'

const PRIVATE_PKI = {
  total: 11, groups_total: 53, truncated: true,
  groups: [
    { issuer: LONG_CA, issuer_dn: `CN=${LONG_CA},O=Kurum A.Ş.,C=TR`, count: 8,
      domains: [LONG_DOMAIN, 'ldap.corp.example.test', 'smtp.corp.example.test', 'imap.corp.example.test', 'pop.corp.example.test'],
      domains_more: 3, teams: [LONG_TEAM, 'Kimlik Yönetimi'], teams_total: 2, teamless: 2 },
    { issuer: 'Corp Root G2', issuer_dn: 'CN=Corp Root G2,O=Corp', count: 2, domains: ['vpn.corp.example.test'],
      domains_more: 1, teams: ['Ağ'], teams_total: 1, teamless: 0 },
    { issuer: null, issuer_dn: null, count: 1, domains: ['x.corp.example.test'], domains_more: 0, teams: [], teams_total: 0, teamless: 1 },
  ],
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

async function smallTargets(locator) {
  return locator.evaluate((r) => [...r.querySelectorAll('button')]
    .filter((b) => b.offsetParent !== null)
    .map((b) => ({ t: (b.getAttribute('aria-label') || b.textContent || '').trim().slice(0, 40), h: b.getBoundingClientRect().height }))
    .filter((x) => x.h < 39))
}

for (const vp of VIEWPORTS) {
  test.describe(`kuantum geçişi F4 sondası (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('özel PKI envanteri bilgi olarak çizilir; uzun adlar sarar; büyük ClientHello nedeni sayılır', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      const base = pqcOverview()
      await mockPqc(page, { data: { ...base, private_pki: PRIVATE_PKI, reasons: { ...base.reasons, LARGE_HELLO_DROPPED: 4 } } })
      await page.goto('/?tab=quantum')
      await expect(page.locator('[data-slot="pqp-page"][data-state="ok"]')).toBeVisible({ timeout: 20_000 })
      const card = page.locator('[data-slot="pqp-private"]')
      await expect(card).toBeVisible()
      await expect(card.locator('[data-slot="pqp-private-info"]')).toHaveText('Information')
      await expect(card.locator('[data-slot="pqp-private-group"]')).toHaveCount(3)
      await expect(card.getByText(LONG_CA)).toBeVisible()
      await expect(card.getByText(LONG_DOMAIN)).toBeVisible()
      await expect(card.locator('[data-slot="pqp-private-groups-more"]')).toContainText('50')
      await expect(page.locator('[data-slot="pqp-reason"][data-code="LARGE_HELLO_DROPPED"]')).toContainText('4')
      await noPageOverflow(page)
      expect(await clipped(card), 'kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(card), 'küçük dokunma hedefleri').toEqual([])
      await card.scrollIntoViewIfNeeded()
      await page.screenshot({ path: `test-results/pqc-probe-private-${vp.name}.png`, fullPage: true })
      await card.getByText(LONG_DOMAIN).click()
      await expect.poll(() => new URL(page.url()).searchParams.get('tab')).toBe('dashboard')
      expect(new URL(page.url()).searchParams.get('domain')).toBe(LONG_DOMAIN)
    })

    test('STARTTLS ucu: SSL sekmesi bağlantı hatası kartında açıklama + kuantum satırları sığar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page, { perms: PERMS })
      await mockCertApi(page)
      await page.route((u) => new URL(u).pathname === `/api/check-preview/${CERT_DOMAINS.healthy}`, async (route) => {
        const data = {
          ...previewFor(CERT_DOMAINS.healthy),
          status: 'error', error_class: 'SSL', error_stage: 'handshake', port: 587,
          error: 'Unsupported or unrecognized SSL message',
          pq_starttls: 'SMTP', pq_key_exchange: 'UNKNOWN', tls13_supported: true, pq_hello_compat: 'failed',
          pqc_level: 'RISK', pqc_reasons: ['LARGE_HELLO_DROPPED'],
        }
        await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data }) })
      })
      await page.goto('/?tab=dashboard')
      await page.locator(`[data-slot="card"][data-domain="${CERT_DOMAINS.healthy}"] [data-cert-open]`).first().click({ timeout: 20_000 })
      const modal = page.locator('[data-slot="dialog-content"]').first()
      const err = modal.locator('[data-slot="ssl-error"]')
      await expect(err).toBeVisible({ timeout: 20_000 })
      await expect(err.locator('[data-slot="ssl-error-starttls"]')).toContainText('does not speak STARTTLS')
      const checks = err.locator('[data-slot="ssl-check"]')
      await expect(checks).toHaveCount(3)
      await expect(err.locator('[data-slot="ssl-check"][data-check="pqhello"]')).toHaveAttribute('data-status', 'warn')
      await noPageOverflow(page)
      expect(await clipped(err), 'kartta kırpılan metin').toEqual([])
      const overflow = await modal.evaluate((el) => {
        const body = el.querySelector('[data-slot="ssl-panel"]')
        return body ? body.scrollWidth - body.clientWidth : 0
      })
      expect(overflow, 'SSL paneli yatay taşıyor').toBeLessThanOrEqual(1)
      if (vp.touch) expect(await smallTargets(err), 'küçük dokunma hedefleri').toEqual([])
      await page.screenshot({ path: `test-results/pqc-probe-starttls-${vp.name}.png`, fullPage: true })
    })
  })
}
