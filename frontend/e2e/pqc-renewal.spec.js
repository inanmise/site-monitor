import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, pqcOverview, PQC_LONG_DOMAIN, PQC_TEAM_LONG } from './support/pqcMocks.js'
import { CERT_DOMAINS, PERMS, mockCertApi, previewFor } from './support/certMocks.js'
import { VIEWPORTS, checkLayout, recordRequests } from './support/layoutAudit.js'

// 2026-12-24 (kuantum geçişi paket K-C): "Yenilendi, hâlâ etkilenen" kartı (yenileme tuzağı + veren CA rehberi + kesim
// günü + sabitleme uyarısı), "Sertifika ömrü hazırlığı" kartı (200 / 100 / 47 gün, takım başına iş yükü), eylem satırı
// rozetleri ve sertifika penceresi satırları. Telefon 390 ve tablet 768 GERÇEK dokunmatik, dizüstü 1280: yatay taşma yok,
// kırpılan ad yok, dokunma hedefleri ≥ 40 px; eski sunucu (bloklar yok) kart çizmez.
const UG_LONG = 'Kurumsal Uygulama Geliştirme ve Entegrasyon Takımı (Ödeme / Kart Sistemleri)'

function kcOverview() {
  const base = pqcOverview()
  return pqcOverview({
    top: base.top.map((r, i) => (i === 0 ? {
      ...r, renewal_trap: true, renewed_at: '2026-11-03T07:00:00Z', ssl_pinned_affected: true,
      issuer_guidance: { code: 'GTS_WE_P256', issuer: 'WE1', cutoff: '2027-01-12', cutoff_days_left: 19, next: 'WE6–WE10' },
    } : r)),
    pinned_affected: { count: 1, truncated: false, top: [{ domain: PQC_LONG_DOMAIN, port: 443, team_id: 41, team_name: PQC_TEAM_LONG,
      issuer_cn: 'WE1', chrome_p256_ca_link: 'INTERMEDIATE' }] },
    renewal_trap: {
      status: 'ok', history_days: 180, candidates: 3, count: 2, unknown: 1, not_renewed: 0, not_latest: 0,
      by_issuer: [
        { issuer: 'WE1', candidates: 2, traps: 2, guidance: { code: 'GTS_WE_P256', cutoff: '2027-01-12', cutoff_days_left: 19, next: 'WE6–WE10' } },
        { issuer: 'Kurumsal Örnek Güvenli Sunucu Sertifika Otoritesi ECC 2023 – Uzun Ad', candidates: 1, traps: 0, guidance: { code: 'GENERIC' } },
      ],
      by_issuer_total: 2,
      top: [
        { domain: PQC_LONG_DOMAIN, port: 443, team_id: 41, team_name: PQC_TEAM_LONG, tier: 1, issuer_cn: 'WE1',
          renewed_at: '2026-11-03T07:00:00Z', previous_not_after: '2026-12-10T00:00:00Z', not_after: '2027-02-01T00:00:00Z',
          guidance: { code: 'GTS_WE_P256', cutoff: '2027-01-12', cutoff_days_left: 19, next: 'WE6–WE10' }, ssl_pinned: true },
        { domain: 'odeme.example.com', port: 8443, team_id: 7, team_name: 'Ödeme Sistemleri', tier: 2, issuer_cn: 'WE1',
          renewed_at: '2026-10-20T07:00:00Z', previous_not_after: '2026-11-25T00:00:00Z', not_after: '2027-01-18T00:00:00Z',
          guidance: { code: 'GTS_WE_P256', cutoff: '2027-01-12', cutoff_days_left: 19, next: 'WE6–WE10' }, ssl_pinned: false },
      ],
      top_total: 2, top_truncated: false,
    },
    lifetime: {
      status: 'ok', history_days: 180, history_readable: true, considered: 34, unknown: 2, excluded_private: 6, excluded_uploaded: 2,
      buckets: { le_47: 0, le_100: 20, le_200: 2, le_398: 10, over_398: 0 },
      regimes: [
        { key: 'r200', days: 200, from: '2026-03-15', in_force: true, fits: 22, over: 10 },
        { key: 'r100', days: 100, from: '2027-03-15', in_force: false, fits: 20, over: 12 },
        { key: 'r47', days: 47, from: '2029-03-15', in_force: false, fits: 0, over: 32 },
      ],
      cadence: { history: 25, validity: 7 },
      manual_likely: { count: 10, long_validity: 10, irregular: 2, no_history: 1 },
      workload: { current: 95, r200: 120, r100: 128, r47: 256, lower_bound: true },
      by_team: [
        { team_id: 41, team_name: PQC_TEAM_LONG, total: 18, unknown: 1, fits: { r200: 12, r100: 11, r47: 0 }, manual_likely: 5,
          workload: { current: 50, r200: 64, r100: 68, r47: 136 } },
        { team_id: 52, team_name: UG_LONG, total: 9, unknown: 0, fits: { r200: 6, r100: 6, r47: 0 }, manual_likely: 3,
          workload: { current: 30, r200: 36, r100: 36, r47: 72 } },
        { team_id: null, team_name: null, total: 7, unknown: 1, fits: { r200: 4, r100: 3, r47: 0 }, manual_likely: 2,
          workload: { current: 15, r200: 20, r100: 24, r47: 48 } },
      ],
      top: Array.from({ length: 30 }, (_, i) => ({
        domain: i === 0 ? PQC_LONG_DOMAIN : `elle-${i}.example.com`, port: 443, team_id: 41, team_name: PQC_TEAM_LONG, tier: 1,
        validity_days: 397, bucket: 'le_398', cadence_days: 365, cadence_source: 'history',
        manual_reasons: i % 3 === 0 ? ['LONG_VALIDITY', 'IRREGULAR'] : ['LONG_VALIDITY'],
        renewals: { current: 1, r200: 2, r100: 4, r47: 8 },
      })),
      top_total: 30, top_truncated: false,
    },
  })
}

for (const vp of VIEWPORTS) {
  test.describe(`kuantum K-C (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('yenileme tuzağı + ömür kartları sığar; eylem rozetleri; kayıt sertifika penceresini açar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockPqc(page, { data: kcOverview() })
      await page.goto('/?tab=quantum')
      const trap = page.locator('[data-slot="pqp-kc-trap"][data-state="ok"]')
      await expect(trap).toBeVisible({ timeout: 20_000 })
      await expect(trap).toHaveAttribute('data-tone', 'warning')
      await expect(trap.locator('[data-slot="pqp-kc-trap-row"]')).toHaveCount(2)
      await expect(trap.locator('[data-slot="pqp-kc-issuer"]').first()).toContainText('WE6–WE10')
      await expect(trap.locator('[data-slot="pqp-kc-issuer"]').first()).toContainText('12 January 2027')
      await expect(trap.locator('[data-slot="pqp-kc-cutoff"]').first()).toContainText('not safe yet — 19 days to go')
      await expect(trap.locator('[data-slot="pqp-kc-pinned"]')).toBeVisible()
      await trap.scrollIntoViewIfNeeded()
      await checkLayout(page, `${vp.name} tuzak kartı`, '[data-slot="pqp-kc-trap"]')

      const life = page.locator('[data-slot="pqp-kc-lifetime"]')
      await expect(life).toBeVisible()
      await expect(life.locator('[data-slot="pqp-kc-regime"]')).toHaveCount(3)
      await expect(life.locator('[data-slot="pqp-kc-work"]').nth(3)).toContainText('at least 256')
      await expect(life.locator('[data-slot="pqp-kc-team"]')).toHaveCount(3)
      await expect(life.getByText(UG_LONG).first()).toBeVisible()
      const layout = await life.locator('[data-layout]').first().getAttribute('data-layout')
      expect(layout).toBe(vp.width >= 1280 ? 'table' : 'cards')
      // Standart sayfalama (panel, 25'ten fazla satırda çubuk): 30 kayıt → 25 + ikinci sayfada 5.
      await expect(life.locator('[data-slot="pqp-kc-manual-row"]')).toHaveCount(25)
      await expect(life.locator('[data-slot="pqp-kc-manual-renewals"]').first()).toContainText('at 47 days 8')
      const pager = life.locator('[data-slot="pagination-bar"]')
      await expect(pager).toBeVisible()
      await pager.scrollIntoViewIfNeeded()
      await checkLayout(page, `${vp.name} ömür kartı sayfalama`, '[data-slot="pqp-kc-lifetime"]')
      await pager.getByRole('button', { name: /next/i }).first().click()
      await expect(life.locator('[data-slot="pqp-kc-manual-row"]')).toHaveCount(5)
      await expect(life.locator('[data-slot="pqp-kc-manual-row"]').first()).toContainText('elle-25.example.com')
      await life.scrollIntoViewIfNeeded()
      await checkLayout(page, `${vp.name} ömür kartı`, '[data-slot="pqp-kc-lifetime"]')

      const action = page.locator('[data-slot="pqp-action"]').first()
      await expect(action.locator('[data-slot="pqp-action-trap"]')).toBeVisible()
      await expect(action.locator('[data-slot="pqp-action-pinned"]')).toBeVisible()
      await expect(action.locator('[data-slot="pqp-action-guide"]')).toContainText('WE6–WE10')
      await action.scrollIntoViewIfNeeded()
      await checkLayout(page, `${vp.name} eylem satırı`, '[data-slot="pqp-actions"]')
      await page.screenshot({ path: `test-results/pqc-renewal-${vp.name}.png`, fullPage: true })

      await trap.locator('[data-slot="pqp-kc-trap-open"]').first().click()
      await expect.poll(() => new URL(page.url()).searchParams.get('tab')).toBe('dashboard')
      expect(new URL(page.url()).searchParams.get('domain')).toBe(PQC_LONG_DOMAIN)
    })

    test('geçmiş okunamadı: sayılar "—", liste yok; eski sunucu kart çizmez', async ({ page }) => {
      test.setTimeout(90_000)
      await mockApi(page)
      const d = kcOverview()
      await mockPqc(page, { data: { ...d, renewal_trap: { ...d.renewal_trap, status: 'unavailable', count: 0, top: [] },
        lifetime: { ...d.lifetime, status: 'partial' } } })
      await page.goto('/?tab=quantum')
      const trap = page.locator('[data-slot="pqp-kc-trap"][data-state="unavailable"]')
      await expect(trap).toBeVisible({ timeout: 20_000 })
      await expect(trap).toHaveAttribute('data-tone', 'neutral')
      await expect(trap.locator('[data-slot="pqp-kc-trap-count"]')).toContainText('—')
      await expect(trap.locator('[data-slot="pqp-kc-trap-row"]')).toHaveCount(0)
      await expect(page.locator('[data-slot="pqp-kc-life-partial"]')).toBeVisible()
      await trap.scrollIntoViewIfNeeded()
      await checkLayout(page, `${vp.name} okunamadı`, '[data-slot="pqp-kc-trap"]')

      await page.unroute((u) => new URL(u).pathname === '/api/pqc/overview')
      await mockPqc(page, { data: pqcOverview() })
      await page.locator('[data-slot="pqp-refresh"]').first().click()
      await expect(page.locator('[data-slot="pqp-kc-trap"]')).toHaveCount(0, { timeout: 20_000 })
      await expect(page.locator('[data-slot="pqp-kc-lifetime"]')).toHaveCount(0)
    })

    test('sertifika penceresi: K-C satırları sığar', async ({ page }) => {
      test.setTimeout(120_000)
      const reqs = recordRequests(page)
      await mockApi(page, { perms: PERMS })
      await mockCertApi(page)
      await mockPqc(page)
      await page.route((u) => new URL(u).pathname === `/api/check-preview/${CERT_DOMAINS.healthy}`, (route) => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ success: true, data: { ...previewFor(CERT_DOMAINS.healthy), pqc_level: 'CRITICAL',
          pqc_reasons: ['CHROME_P256_CA'], chrome_p256_ca: 'AFFECTED', chrome_p256_ca_link: 'INTERMEDIATE',
          tls13_supported: true, pq_kex_group: 'X25519MLKEM768' } }),
      }))
      await page.route((u) => new URL(u).pathname === '/api/pqc/cert-insight', (route) => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ success: true, data: {
          domain: CERT_DOMAINS.healthy, port: 443, uploaded: false, history_available: true,
          trap: { state: 'TRAP', renewed_at: '2026-11-03T07:00:00Z', issuer_cn: 'WE1', history_days: 180, history_readable: true,
            guidance: { code: 'GTS_WE_P256', cutoff: '2027-01-12', cutoff_days_left: 19, next: 'WE6–WE10' } },
          pinning: { pinned: true, affected: true },
          lifetime: { known: true, validity_days: 90, bucket: 'le_100', fits: { r200: true, r100: true, r47: false },
            cadence_days: 60, cadence_source: 'history', manual_reasons: [], renewals: { current: 6.1, r200: 2, r100: 4, r47: 8 }, history_days: 180, history_readable: true },
        } }),
      }))
      await page.goto('/?tab=dashboard')
      await page.locator(`[data-slot="card"][data-domain="${CERT_DOMAINS.healthy}"] [data-cert-open]`).first().click({ timeout: 20_000 })
      const kc = page.locator('[data-slot="pqc-cert-kc"][data-state="ok"]')
      await expect(kc).toBeVisible({ timeout: 20_000 })
      await expect(kc.locator('[data-slot="pqc-cert-kc-trap"]')).toHaveAttribute('data-state', 'TRAP')
      await expect(kc.locator('[data-slot="pqc-cert-kc-pinned"]')).toBeVisible()
      await expect(kc.locator('[data-slot="pqc-cert-kc-fit"][data-fits="false"]')).toHaveCount(1)
      await expect(kc.locator('[data-slot="pqc-cert-kc-renewals"]')).toContainText('today ~6.1')
      await kc.scrollIntoViewIfNeeded()
      await checkLayout(page, `${vp.name} sertifika penceresi`, '[data-slot="pqc-cert-kc"]')
      expect(reqs.filter((r) => r.path === '/api/pqc/cert-insight')).toHaveLength(1)
      expect(reqs.find((r) => r.path === '/api/pqc/cert-insight').search).toContain(`domain=${encodeURIComponent(CERT_DOMAINS.healthy)}`)
    })
  })
}
