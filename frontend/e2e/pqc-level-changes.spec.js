import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, PQC_LONG_DOMAIN, PQC_TEAM_LONG } from './support/pqcMocks.js'
import { CERT_DOMAINS, PERMS, mockCertApi, previewFor } from './support/certMocks.js'
import { VIEWPORTS, checkLayout, pathIs, recordRequests } from './support/layoutAudit.js'

// 2026-12-24 (kullanıcı bildirimi: "PQ Risk → Hazır olunca push geliyor ama geçmişte görünmüyor"): Kuantum Geçişi
// sayfasındaki "Seviye değişiklikleri" kartı ve sertifika penceresinin "Son değişiklik" satırı. Telefon 390 ve tablet 768
// GERÇEK dokunmatik, dizüstü 1280: yatay taşma yok, kırpılan ad yok, dokunma hedefleri ≥ 40 px; tür süzgeci sunucuya
// gider, alan adı sertifika penceresini açar, satırdaki "Geçmişi gör" geçmişi o alan adıyla süzülmüş açar.
const UG_LONG = 'Kurumsal Uygulama Geliştirme ve Entegrasyon Takımı (Ödeme / Kart Sistemleri)'

function levelRow(i) {
  const regress = i % 3 === 1
  const notify = i % 4 === 0
    ? { state: 'SENT', code: 'SENT', detailed: true, notified_at: '2026-12-20T09:31:00',
      teams: [
        { team_id: 41, team_name: PQC_TEAM_LONG, mail: 'MEMBERS', members: 4, push: 4 },
        { team_id: 52, team_name: UG_LONG, mail: 'TEAM', members: 0, push: 2 },
      ] }
    : i % 4 === 1
      ? { state: 'FAILED: SMTP', code: 'FAILED', detailed: false, teams: [] }
      : i % 4 === 2
        ? { state: 'UNKNOWN', code: 'RESULT_UNKNOWN', detailed: false, teams: [] }
        : { state: null, code: 'NOT_NOTIFIED', detailed: false, teams: [] }
  return {
    id: 1000 - i,
    domain: i === 0 ? PQC_LONG_DOMAIN : `servis-${i}.example.com`,
    team_id: 41, team_name: PQC_TEAM_LONG, ug_team_id: i % 2 ? 52 : null, ug_team_name: i % 2 ? UG_LONG : null,
    from_level: regress ? 'READY' : 'RISK', to_level: regress ? 'CRITICAL' : 'READY',
    kind: regress ? 'REGRESS' : 'IMPROVE',
    changed_at: `2026-12-${String(20 - (i % 15)).padStart(2, '0')}T09:30:00`,
    notify,
  }
}

const ALL_ROWS = Array.from({ length: 30 }, (_, i) => levelRow(i))

async function mockLevelChanges(page, { status = 200, rows = ALL_ROWS } = {}) {
  await page.route((u) => new URL(u).pathname === '/api/pqc/level-changes', (route) => {
    if (status !== 200) {
      return route.fulfill({ status, contentType: 'application/json',
        body: JSON.stringify({ success: false, code: status === 404 ? 'NOT_FOUND' : 'INTERNAL_ERROR', error: 'x' }) })
    }
    const q = new URL(route.request().url()).searchParams
    const kind = q.get('kind')
    const domain = (q.get('domain') || '').toLowerCase()
    let list = rows
    if (kind === 'regress') list = list.filter((r) => r.kind === 'REGRESS')
    if (kind === 'improve') list = list.filter((r) => r.kind === 'IMPROVE')
    if (domain) list = list.filter((r) => r.domain.toLowerCase() === domain)
    const page0 = Number(q.get('page') || 0)
    const size = Number(q.get('size') || 25)
    const slice = list.slice(page0 * size, page0 * size + size)
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: {
      rows: slice, page: page0, size, total: list.length, total_capped: false, truncated: false,
      has_more: (page0 + 1) * size < list.length, days: Number(q.get('days') || 90), kind: kind || 'all', domain: domain || null, max_size: 200,
    } }) })
  })
}

for (const vp of VIEWPORTS) {
  test.describe(`kuantum seviye değişiklikleri (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('kart sığar; tür süzgeci sunucuya gider; alan adı sertifika penceresini açar', async ({ page }) => {
      test.setTimeout(120_000)
      const reqs = recordRequests(page)
      await mockApi(page)
      await mockPqc(page)
      await mockLevelChanges(page)
      await page.goto('/?tab=quantum')
      const card = page.locator('[data-slot="pqp-level-changes"][data-state="ok"]')
      await expect(card).toBeVisible({ timeout: 20_000 })
      await card.scrollIntoViewIfNeeded()
      await expect(card.locator('[data-slot="pqp-lc-row"]')).toHaveCount(25)
      await expect(card.locator('[data-slot="pagination-bar"]')).toBeVisible()
      await expect(card.getByText(PQC_LONG_DOMAIN)).toBeVisible()
      await expect(card.locator('[data-slot="pqp-lc-team-notify"]').first())
        .toContainText("no team address — e-mail sent to 4 members' personal addresses")
      const layout = await card.locator('[data-layout]').first().getAttribute('data-layout')
      expect(layout).toBe(vp.width >= 1280 ? 'table' : 'cards')
      // Yalnız READY seviye rozeti yeşil; bildirim rozetleri sözcükle
      const greens = await card.locator('[data-slot="pqp-lc-level"]').evaluateAll((els) => els
        .filter((e) => /success/.test(e.className)).map((e) => e.getAttribute('data-level')))
      expect(new Set(greens)).toEqual(new Set(['READY']))
      await checkLayout(page, `${vp.name} kart`, '[data-slot="pqp-level-changes"]')

      await card.getByRole('button', { name: 'Got worse' }).click()
      await expect.poll(() => reqs.filter((r) => r.path === '/api/pqc/level-changes' && r.search.includes('kind=regress')).length)
        .toBeGreaterThan(0)
      await expect(page.locator('[data-slot="pqp-level-changes"][data-state="ok"] [data-slot="pqp-lc-row"][data-kind="IMPROVE"]')).toHaveCount(0)
      await expect(page.locator('[data-slot="pqp-level-changes"] [data-slot="pqp-lc-row"]').first()).toHaveAttribute('data-kind', 'REGRESS')
      await expect.poll(() => new URL(page.url()).searchParams.get('pqp_lck')).toBe('regress')
      await checkLayout(page, `${vp.name} süzgeç`, '[data-slot="pqp-level-changes"]')
      await page.screenshot({ path: `test-results/pqc-level-changes-${vp.name}.png`, fullPage: true })

      await page.locator('[data-slot="pqp-level-changes"] [data-slot="pqp-lc-domain"]').first().click()
      await expect.poll(() => new URL(page.url()).searchParams.get('tab')).toBe('dashboard')
      expect(new URL(page.url()).searchParams.get('open')).toBe('cert')
      expect(new URL(page.url()).searchParams.get('domain')).toMatch(/^servis-\d+\.example\.com$/)
    })

    test('okunamadı ve eski sunucu durumları sığar; yeniden dene okur', async ({ page }) => {
      test.setTimeout(90_000)
      await mockApi(page)
      await mockPqc(page)
      await mockLevelChanges(page, { status: 500 })
      await page.goto('/?tab=quantum')
      const failed = page.locator('[data-slot="pqp-level-changes"][data-state="failed"]')
      await expect(failed).toBeVisible({ timeout: 20_000 })
      await expect(failed.locator('[data-slot="pqp-lc-empty"]')).toHaveCount(0)
      await checkLayout(page, `${vp.name} okunamadı`, '[data-slot="pqp-level-changes"]')
      await page.unroute(pathIs('/api/pqc/level-changes'))
      await mockLevelChanges(page, { status: 404 })
      await failed.locator('[data-slot="pqp-lc-retry"]').click()
      const old = page.locator('[data-slot="pqp-level-changes"][data-state="unsupported"]')
      await expect(old).toBeVisible()
      await expect(old).toContainText('Not in this version')
      await checkLayout(page, `${vp.name} eski sunucu`, '[data-slot="pqp-level-changes"]')
    })

    test('sertifika penceresi: son değişiklik satırı sığar; "Geçmişi gör" süzülmüş geçmişi açar', async ({ page }) => {
      test.setTimeout(120_000)
      const reqs = recordRequests(page)
      await mockApi(page, { perms: PERMS })
      await mockCertApi(page)
      await mockPqc(page)
      const certRow = { ...levelRow(4), domain: CERT_DOMAINS.healthy }
      await mockLevelChanges(page, { rows: [certRow, ...ALL_ROWS] })
      await page.route((u) => new URL(u).pathname === `/api/check-preview/${CERT_DOMAINS.healthy}`, (route) => route.fulfill({
        status: 200, contentType: 'application/json',
        body: JSON.stringify({ success: true, data: { ...previewFor(CERT_DOMAINS.healthy), pqc_level: 'READY', pqc_reasons: [],
          tls13_supported: true, pq_kex_group: 'X25519MLKEM768' } }),
      }))
      await page.goto('/?tab=dashboard')
      await page.locator(`[data-slot="card"][data-domain="${CERT_DOMAINS.healthy}"] [data-cert-open]`).first().click({ timeout: 20_000 })
      const line = page.locator('[data-slot="pqc-cert-last-change"][data-state="ok"]')
      await expect(line).toBeVisible({ timeout: 20_000 })
      await expect(line).toContainText('Last change:')
      await expect(line.locator('[data-slot="pqc-cert-last-change-notify"]')).toHaveAttribute('data-code', 'SENT')
      await line.scrollIntoViewIfNeeded()
      await checkLayout(page, `${vp.name} son değişiklik`, '[data-slot="pqc-cert-last-change"]')
      expect(reqs.some((r) => r.path === '/api/pqc/level-changes' && r.search.includes('size=1')
        && r.search.includes(`domain=${encodeURIComponent(CERT_DOMAINS.healthy)}`))).toBe(true)

      await line.locator('[data-slot="pqc-cert-last-change-open"]').click()
      await expect.poll(() => new URL(page.url()).searchParams.get('tab')).toBe('quantum')
      expect(new URL(page.url()).searchParams.get('pqp_lcd')).toBe(CERT_DOMAINS.healthy)
      await expect(page.locator('[data-slot="pqc-cert-last-change"]')).toHaveCount(0)
      const card = page.locator('[data-slot="pqp-level-changes"][data-state="ok"]')
      await expect(card).toBeVisible({ timeout: 20_000 })
      await expect(card.locator('[data-slot="pqp-lc-domain-filter"]')).toContainText(CERT_DOMAINS.healthy)
      await expect(card.locator('[data-slot="pqp-lc-row"]')).toHaveCount(1)
      expect(reqs.some((r) => r.path === '/api/pqc/level-changes' && r.search.includes('scope=all')
        && r.search.includes('days=400') && !r.search.includes('size=1'))).toBe(true)
      await checkLayout(page, `${vp.name} süzülmüş geçmiş`, '[data-slot="pqp-level-changes"]')
    })
  })
}
