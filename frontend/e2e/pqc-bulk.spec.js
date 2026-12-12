import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, PQC_TEAM_LONG, PQC_LONG_DOMAIN } from './support/pqcMocks.js'

// 2026-12-11 (kuantum geçişi paket B): Toplu tarama ve Tedarikçi listesi görünümleri. Telefon 390 ve tablet 768 GERÇEK
// dokunmatik, masaüstü 1280: yatay taşma yok, kırpılma yok, dokunma hedefleri ≥ 40 px; sonuç / liste tablosu geniş
// kapsayıcıda, daha darda kart. API taklit edilir.
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]

const LIMITS = { max_hosts: 200, max_input_chars: 20000, per_hour: 10, deadline_seconds: 900, host_cap_seconds: 30,
  keep_days: 30, watch_max_per_team: 200 }

function result(i, host, over = {}) {
  return { i, host, port: 443, status: 'ok', level: 'READY', reasons: [], tls13: true, pq_kex: 'SUPPORTED',
    pq_group: 'X25519MLKEM768', chrome_p256: 'OK', issuer_cn: 'Kurumsal Sertifika Otoritesi Genel Amaçlı Ara CA G2',
    not_after: '2027-06-01T00:00:00Z', days_remaining: 170, key_alg: 'EC', key_size: 256, error: null, ...over }
}

const RESULTS = [
  result(1, PQC_LONG_DOMAIN, { level: 'CRITICAL', reasons: ['CHAIN_P256_CA'], chrome_p256: 'AFFECTED', pq_kex: 'NOT_SUPPORTED', pq_group: null }),
  result(2, 'tedarikci-odeme.example.net', { level: 'RISK', reasons: ['NO_PQ_KEX'], pq_kex: 'NOT_SUPPORTED', pq_group: null }),
  result(3, 'hazir.example.org'),
  result(4, 'ulasilamayan.example.com', { status: 'timeout', level: 'UNKNOWN', reasons: [], tls13: null, pq_kex: 'UNKNOWN',
    chrome_p256: 'UNKNOWN', issuer_cn: null, not_after: null, days_remaining: null, error: 'host_cap', reason: 'host_cap' }),
]

function scan(over = {}) {
  return { id: 7, owner_name: 'Ayşe Yılmaz', status: 'DONE', end_reason: null, use_proxy: false, total: 4, done: 4,
    invalid_count: 0, cancel_requested: false, created_at: '2026-12-11T09:00:00Z', finished_at: '2026-12-11T09:01:00Z',
    heartbeat_age_ms: 0, levels: { CRITICAL: 1, RISK: 1, READY: 1, UNKNOWN: 1 }, ...over }
}

function watchHosts() {
  const history = Array.from({ length: 30 }, (_, k) => {
    const d = new Date(Date.UTC(2026, 10, 12 + k))
    return { day: d.toISOString().slice(0, 10), status: 'OK', level: k < 20 ? 'READY' : 'RISK' }
  })
  return [
    { id: 1, team_id: 5, team_name: PQC_TEAM_LONG, host: PQC_LONG_DOMAIN, port: 443, use_proxy: true,
      note: 'Ödeme sağlayıcısı — sözleşme yenileme görüşmesinde kuantum geçişi planı istendi',
      created_at: '2026-11-01T08:00:00Z', created_by_name: 'Mehmet Demir (Dijital Kanallar / Uzman)',
      last_scan_at: '2026-12-11T04:00:00Z', last_status: 'OK', last_level: 'RISK',
      last: result(0, PQC_LONG_DOMAIN, { level: 'RISK', reasons: ['NO_PQ_KEX'], pq_kex: 'NOT_SUPPORTED' }),
      history, change: { day: '2026-12-02', from: 'READY', to: 'RISK', direction: 'worse' }, can_edit: true },
    { id: 2, team_id: 5, team_name: PQC_TEAM_LONG, host: 'yeni-tedarikci.example.net', port: 8443, use_proxy: false,
      note: null, created_at: '2026-12-11T08:00:00Z', created_by_name: 'Ayşe Yılmaz',
      last_scan_at: null, last_status: null, last_level: null, last: null, history: [], change: null, can_edit: true },
  ]
}

async function mockBulk(page) {
  await page.route((u) => new URL(u).pathname === '/api/pqc/bulk-scans', (route) => {
    if (route.request().method() === 'POST') {
      return route.fulfill({ json: { success: true, data: { scan: scan({ status: 'RUNNING', done: 0, finished_at: null }) } } })
    }
    return route.fulfill({ json: { success: true, data: { scans: [scan()], limits: LIMITS, can_start: true } } })
  })
  await page.route((u) => new URL(u).pathname === '/api/pqc/bulk-scans/7', (route) =>
    route.fulfill({ json: { success: true, data: { scan: scan(), results: RESULTS, last_id: 4, complete: true, not_scanned: [] } } }))
  await page.route((u) => new URL(u).pathname === '/api/pqc/watch', (route) =>
    route.fulfill({ json: { success: true, data: { today: '2026-12-11', history_days: 30, max_per_team: 200,
      hosts: watchHosts(), teams: [{ id: 5, name: PQC_TEAM_LONG }], can_edit: true, write_team_ids: null } } }))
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
  return root.evaluate((r) => [...r.querySelectorAll('button, [role="checkbox"], select, input:not([type="hidden"]):not([type="file"]), textarea')]
    // Radix form içinde gizli bir "bubble" input çizer (aria-hidden) — dokunma hedefi değil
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

for (const vp of VIEWPORTS) {
  test.describe(`kuantum toplu tarama ve tedarikçi listesi (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('toplu tarama: önizleme, başlat, sonuçlar sığar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockPqc(page)
      await mockBulk(page)
      await page.goto('/?tab=quantum&pqp_view=bulk')
      const root = page.locator('[data-slot="pqb-page"]')
      await expect(root.locator('[data-slot="pqb-text"]')).toBeVisible({ timeout: 20_000 })
      await root.locator('[data-slot="pqb-text"]').fill(`${PQC_LONG_DOMAIN}\ntedarikci-odeme.example.net:8443\nhazir.example.org\nbad host`)
      await expect(root.locator('[data-slot="pqb-count"]')).toBeVisible()
      await expect(root.locator('[data-slot="pqb-error"]')).toHaveCount(1)
      await root.locator('[data-slot="pqb-start"]').click()
      await expect(page.locator('[data-slot="pqb-scan"][data-complete]')).toBeVisible({ timeout: 20_000 })
      await expect(page.locator('[data-slot="pqb-chip"]').first()).toBeVisible()
      const layout = vp.width >= 1280 ? 'pqb-table' : 'pqb-cards'
      await expect(page.locator(`[data-slot="${layout}"]`)).toBeVisible()
      await expect(page.getByText(PQC_LONG_DOMAIN).first()).toBeVisible()
      await noPageOverflow(page)
      expect(await clipped(root), 'kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(root), 'küçük dokunma hedefleri').toEqual([])
      await page.screenshot({ path: `test-results/pqc-bulk-${vp.name}.png`, fullPage: true })
    })

    test('tedarikçi listesi: kutucuklar, şerit, satır menüsü sığar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockPqc(page)
      await mockBulk(page)
      await page.goto('/?tab=quantum&pqp_view=watch')
      const root = page.locator('[data-slot="pqw-page"][data-state="ok"]')
      await expect(root).toBeVisible({ timeout: 20_000 })
      await expect(root.locator('[data-slot="pqw-strip"]').first()).toBeVisible()
      await expect(root.locator('[data-slot="pqw-change"]').first()).toHaveAttribute('data-dir', 'worse')
      await expect(root.locator('[data-slot="pqw-last"][data-state="ok"]')).toHaveCount(1)
      await expect(root.locator('[data-slot="pqw-cell"][data-level="RISK"]')).toHaveCount(10)
      await expect(page.getByText(PQC_TEAM_LONG).first()).toBeVisible()
      const layout = vp.width >= 1280 ? 'pqw-table' : 'pqw-cards'
      await expect(page.locator(`[data-slot="${layout}"]`)).toBeVisible()
      await noPageOverflow(page)
      expect(await clipped(root), 'kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(root), 'küçük dokunma hedefleri').toEqual([])
      await page.screenshot({ path: `test-results/pqc-watch-${vp.name}.png`, fullPage: true })
    })
  })
}
