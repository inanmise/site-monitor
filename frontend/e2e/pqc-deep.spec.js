import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, pqcOverview, PQC_LONG_DOMAIN } from './support/pqcMocks.js'
import { CERT_DOMAINS, PERMS, mockCertApi, previewFor } from './support/certMocks.js'
import { GATE_VIEWPORTS, expectLayout } from './support/gateChecks.js'

// 2026-12-25 (kuantum geçişi paket K-A — geniş ölçüm): sertifika penceresinin SSL sekmesinde grup matrisi, HRR, yük
// dengeleyici düğümleri ve PQ imza (ML-DSA) satırları; "Grupları ölç" düğmesi (elle ölçüm, düğüm seçeneği); Kuantum
// Geçişi sayfasında grup dağılımı kartı + özel PKI'da PQ imzalı sertifika sayısı; toplu taramada derin ölçüm satırı.
// Telefon 390 ve tablet 768 GERÇEK dokunmatik, dizüstü 1280: yatay taşma yok, kırpılan metin yok, dokunma hedefleri
// ≥ 40 px. Uzun IPv6 adresleri ve gerçek uzunlukta CA / alan adları. jsdom yerleşim hesaplamaz → gerçek tarayıcı.

const LONG_V6 = '2001:0db8:85a3:0000:0000:8a2e:0370:7334'
const LONG_V6_B = '2001:0db8:85a3:0000:1111:8a2e:0370:aaaa'
const LONG_CA = 'Kurum İçi Kuantum Sonrası Deneme Sertifika Otoritesi – ML-DSA-65 Kök ve Alt CA Ortak Adı 2026 (Test / Operasyon)'

const PQ_GROUPS = {
  status: 'partial',
  groups: { X25519MLKEM768: 'yes', SecP256r1MLKEM768: 'yes', SecP384r1MLKEM1024: 'no', MLKEM1024: 'unknown' },
  draft: 'yes', hrr: true,
}
const PQ_NODES = {
  status: 'ok', total: 3, ready: 2, risk: 1, unknown: 0,
  nodes: [
    { ip: '203.0.113.10', tls13: true, kex: 'SUPPORTED', group: 'X25519MLKEM768', compat: 'ok', level: 'READY' },
    { ip: LONG_V6, tls13: true, kex: 'SUPPORTED', group: 'X25519MLKEM768', compat: 'ok', level: 'READY' },
    { ip: LONG_V6_B, tls13: true, kex: 'NOT_SUPPORTED', group: 'x25519', compat: 'ok', level: 'RISK' },
  ],
}

function sslPreview() {
  const base = previewFor(CERT_DOMAINS.healthy)
  const chain = (base.chain || []).map((c, i) => (i === 0
    ? { ...c, signature_algorithm: 'ML-DSA-65', pq_signature: 'ML-DSA-65', pq_signature_family: 'ML-DSA', pq_signature_verifiable: false }
    : c))
  return {
    ...base, chain,
    signature_algorithm: 'ML-DSA-65', pq_signature: 'ML-DSA-65', pq_signature_family: 'ML-DSA', pq_signature_verifiable: false,
    pq_key_exchange: 'SUPPORTED', tls13_supported: true, pq_kex_group: 'X25519MLKEM768',
    pq_groups: PQ_GROUPS, pq_hrr: true, pq_nodes: PQ_NODES, pq_deep_at: new Date(Date.now() - 3600_000).toISOString(),
    pq_deep_stale: false, pq_deep_can_measure: true,
    pqc_level: 'RISK', pqc_reasons: ['PQ_NODE_NOT_READY'],
  }
}

const MEASURE = {
  success: true,
  data: {
    domain: CERT_DOMAINS.healthy, stored: true, pq_deep_at: new Date().toISOString(), pq_hrr: false,
    pq_groups: { status: 'ok', groups: { X25519MLKEM768: 'yes', SecP256r1MLKEM768: 'no', SecP384r1MLKEM1024: 'no', MLKEM1024: 'no' }, draft: 'no', hrr: false },
    pq_nodes: { ...PQ_NODES, nodes: PQ_NODES.nodes.map((n) => ({ ...n, level: 'READY' })), ready: 3, risk: 0 },
  },
}

const PQ_GROUPS_SUMMARY = {
  measured: 31, stale: 4, not_measured: 7, no_tls13: 5, draft: 2, draft_only: 1, hrr: 6,
  groups: {
    X25519MLKEM768: { yes: 22, no: 9, unknown: 4 },
    SecP256r1MLKEM768: { yes: 8, no: 21, unknown: 6 },
    SecP384r1MLKEM1024: { yes: 3, no: 26, unknown: 6 },
    MLKEM1024: { yes: 0, no: 29, unknown: 6 },
  },
  nodes: { measured: 9, all_ready: 6, some_risk: 2, some_unknown: 1, proxy: 3 },
}

const PRIVATE_PKI = {
  total: 6, groups_total: 2, truncated: false, pq_signed: 3,
  groups: [
    { issuer: LONG_CA, issuer_dn: `CN=${LONG_CA},O=Kurum A.Ş.,C=TR`, count: 4, pq_signed: 3,
      domains: [PQC_LONG_DOMAIN, 'mldsa-deneme.corp.example.test'], domains_more: 2, teams: ['Kurumsal PKI Hizmetleri'],
      teams_total: 1, teamless: 0 },
    { issuer: 'Corp Root G2', issuer_dn: 'CN=Corp Root G2,O=Corp', count: 2, pq_signed: 0,
      domains: ['vpn.corp.example.test'], domains_more: 1, teams: [], teams_total: 0, teamless: 2 },
  ],
}

const LIMITS = { max_hosts: 200, max_input_chars: 20000, per_hour: 10, deadline_seconds: 900, host_cap_seconds: 30,
  keep_days: 30, watch_max_per_team: 200 }

function bulkResult(i, host, over = {}) {
  return { i, host, port: 443, status: 'ok', level: 'READY', reasons: [], tls13: true, pq_kex: 'SUPPORTED',
    pq_group: 'X25519MLKEM768', chrome_p256: 'OK', issuer_cn: 'Kurumsal Sertifika Otoritesi Genel Amaçlı Ara CA G2',
    not_after: '2027-06-01T00:00:00Z', days_remaining: 170, key_alg: 'EC', key_size: 256, error: null, ...over }
}

function bulkScan(over = {}) {
  return { id: 9, owner_name: 'Ayşe Yılmaz', status: 'DONE', end_reason: null, use_proxy: false, total: 2, done: 2,
    invalid_count: 0, cancel_requested: false, created_at: '2026-12-25T09:00:00Z', finished_at: '2026-12-25T09:01:00Z',
    heartbeat_age_ms: 0, levels: { RISK: 2 }, ...over }
}

const BULK_RESULTS = [
  bulkResult(1, PQC_LONG_DOMAIN, { level: 'RISK', reasons: ['PQ_NODE_NOT_READY'], pq_groups: PQ_GROUPS, pq_hrr: true, pq_nodes: PQ_NODES }),
  bulkResult(2, 'taslak-kyber.example.net', { level: 'RISK', reasons: ['PQ_DRAFT_GROUP'], pq_kex: 'NOT_SUPPORTED', pq_group: null,
    pq_groups: { status: 'ok', groups: { X25519MLKEM768: 'no', SecP256r1MLKEM768: 'no', SecP384r1MLKEM1024: 'no', MLKEM1024: 'no' },
      draft: 'yes', hrr: false } }),
]

const ROOTS = '[data-slot="ssl-check"][data-check^="pq"], [data-slot="pqc-cert-deep"], [data-slot="ssl-chain"]'

for (const vp of GATE_VIEWPORTS) {
  test.describe(`kuantum geçişi K-A geniş ölçüm (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('SSL sekmesi: grup matrisi, HRR, düğümler, PQ imza; "Grupları ölç" düğüm seçeneğiyle ölçer', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page, { perms: PERMS })
      await mockCertApi(page)
      await page.route((u) => new URL(u).pathname === `/api/check-preview/${CERT_DOMAINS.healthy}`, (route) =>
        route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: sslPreview() }) }))
      const measured = []
      await page.route((u) => new URL(u).pathname === `/api/certificates/${CERT_DOMAINS.healthy}/pq-deep`, (route) => {
        measured.push({ method: route.request().method(), nodes: new URL(route.request().url()).searchParams.get('nodes') })
        return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(MEASURE) })
      })

      await page.goto('/?tab=dashboard')
      await page.locator(`[data-slot="card"][data-domain="${CERT_DOMAINS.healthy}"] [data-cert-open]`).first().click({ timeout: 20_000 })
      const modal = page.locator('[data-slot="dialog-content"]').first()
      const groups = modal.locator('[data-slot="ssl-checks"] [data-slot="ssl-check"][data-check="pqgroups"]').first()
      await expect(groups).toBeVisible({ timeout: 20_000 })
      await expect(groups.locator('[data-slot="ssl-check-item"]')).toHaveCount(4)
      await expect(groups.locator('[data-slot="ssl-check-item"][data-item="X25519MLKEM768"]')).toHaveAttribute('data-state', 'yes')
      await expect(groups.locator('[data-slot="ssl-check-item"][data-item="MLKEM1024"]')).toHaveAttribute('data-state', 'unknown')
      await expect(modal.locator('[data-slot="ssl-checks"] [data-slot="ssl-check"][data-check="pqhrr"]').first()).toBeVisible()

      const nodes = modal.locator('[data-slot="ssl-checks"] [data-slot="ssl-check"][data-check="pqnodes"]').first()
      await expect(nodes).toHaveAttribute('data-status', 'warn')
      await expect(nodes.locator('[data-slot="ssl-check-item"]')).toHaveCount(3)
      await expect(nodes.locator('[data-slot="ssl-check-item"][data-state="risk"]')).toContainText(LONG_V6_B)
      await expect(nodes.locator('[data-slot="ssl-check-value"]')).toHaveText('2 / 3')

      const sig = modal.locator('[data-slot="ssl-checks"] [data-slot="ssl-check"][data-check="pqsig"]').first()
      await expect(sig).toHaveAttribute('data-status', 'info')
      await expect(sig).toContainText('ML-DSA-65')
      const chainSig = modal.locator('[data-slot="ssl-chain"] [data-slot="pq-signature"]').first()
      await expect(chainSig).toHaveAttribute('data-family', 'ML-DSA')
      await expect(modal.locator('[data-slot="ssl-chain"] [data-slot="pq-signature-unverified"]').first()).toBeVisible()

      const deep = modal.locator('[data-slot="pqc-cert-deep"]')
      await expect(deep).toHaveAttribute('data-state', 'idle')
      await expect(deep.locator('[data-slot="pqc-cert-deep-nodes"]')).toHaveAttribute('data-state', 'checked')
      // Kendiliğinden ölçmez
      expect(measured).toEqual([])

      await expectLayout(page, ROOTS, { touch: vp.touch, label: 'SSL sekmesi derin ölçüm' })
      await deep.scrollIntoViewIfNeeded()
      await page.screenshot({ path: `test-results/pqc-deep-ssl-${vp.name}.png`, fullPage: false })

      await deep.locator('[data-slot="pqc-cert-deep-run"]').click()
      await expect(deep).toHaveAttribute('data-state', 'done', { timeout: 15_000 })
      expect(measured).toEqual([{ method: 'POST', nodes: 'true' }])
      await expect(deep.locator('[data-slot="pqc-cert-deep-done"]')).toBeVisible()
      const doneNodes = deep.locator('[data-slot="ssl-check"][data-check="pqnodes"]')
      await expect(doneNodes).toHaveAttribute('data-status', 'ok')
      await expect(doneNodes.locator('[data-slot="ssl-check-value"]')).toHaveText('3 / 3')
      await expectLayout(page, ROOTS, { touch: vp.touch, label: 'ölçüm sonrası' })
    })

    test('Kuantum Geçişi sayfası: grup dağılımı kartı + özel PKI PQ imzalı sayısı sığar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      const base = pqcOverview()
      await mockPqc(page, { data: { ...base, pq_groups: PQ_GROUPS_SUMMARY, private_pki: PRIVATE_PKI,
        reasons: { ...base.reasons, PQ_DRAFT_GROUP: 2, PQ_NODE_NOT_READY: 2, PQ_NODE_UNMEASURED: 1 } } })
      await page.goto('/?tab=quantum')
      await expect(page.locator('[data-slot="pqp-page"][data-state="ok"]')).toBeVisible({ timeout: 20_000 })

      const card = page.locator('[data-slot="pqp-groups"]')
      await expect(card).toBeVisible()
      await expect(card.locator('[data-slot="pqp-groups-row"]')).toHaveCount(4)
      await expect(card.locator('[data-slot="pqp-groups-row"][data-group="X25519MLKEM768"]')).toContainText('22')
      await expect(card.locator('[data-slot="pqp-groups-draft"]')).toBeVisible()
      await expect(card.locator('[data-slot="pqp-groups-hrr"]')).toBeVisible()
      await expect(card.locator('[data-slot="pqp-groups-nodes"]')).toBeVisible()
      await expect(card.locator('[data-slot="pqp-groups-proxy"]')).toBeVisible()
      for (const code of ['PQ_DRAFT_GROUP', 'PQ_NODE_NOT_READY', 'PQ_NODE_UNMEASURED']) {
        await expect(page.locator(`[data-slot="pqp-reason"][data-code="${code}"]`)).toBeVisible()
      }

      const priv = page.locator('[data-slot="pqp-private"]')
      await expect(priv.locator('[data-slot="pqp-private-pqsigned"]')).toContainText('3')
      await expect(priv.locator('[data-slot="pqp-private-group-pqsigned"]')).toHaveCount(1)
      await expect(priv.getByText(LONG_CA)).toBeVisible()

      await expectLayout(page, '[data-slot="pqp-groups"], [data-slot="pqp-private"]', { touch: vp.touch, label: 'Kuantum sayfası' })
      await card.scrollIntoViewIfNeeded()
      await page.screenshot({ path: `test-results/pqc-deep-page-${vp.name}.png`, fullPage: false })
    })

    test('toplu tarama: düğüm seçeneği isteğe gider, sonuç satırında derin ölçüm çizilir', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockPqc(page)
      let startBody = null
      await page.route((u) => new URL(u).pathname === '/api/pqc/bulk-scans', (route) => {
        if (route.request().method() === 'POST') {
          startBody = route.request().postDataJSON()
          return route.fulfill({ json: { success: true, data: { scan: bulkScan({ status: 'RUNNING', done: 0, finished_at: null }) } } })
        }
        return route.fulfill({ json: { success: true, data: { scans: [], limits: LIMITS, can_start: true } } })
      })
      await page.route((u) => new URL(u).pathname === '/api/pqc/bulk-scans/9', (route) =>
        route.fulfill({ json: { success: true, data: { scan: bulkScan(), results: BULK_RESULTS, last_id: 2, complete: true, not_scanned: [] } } }))

      await page.goto('/?tab=quantum&pqp_view=bulk')
      const root = page.locator('[data-slot="pqb-page"]')
      await expect(root.locator('[data-slot="pqb-text"]')).toBeVisible({ timeout: 20_000 })
      await root.locator('[data-slot="pqb-text"]').fill(`${PQC_LONG_DOMAIN}\ntaslak-kyber.example.net`)
      await root.locator('[data-slot="pqb-nodes"]').click()
      await expect(root.locator('[data-slot="pqb-nodes-note"]')).toBeVisible()
      await root.locator('[data-slot="pqb-start"]').click()
      await expect(page.locator('[data-slot="pqb-scan"][data-complete]')).toBeVisible({ timeout: 20_000 })
      expect(startBody?.nodes).toBe(true)

      const lines = page.locator('[data-slot="pq-deep-line"]:visible')
      await expect(lines).toHaveCount(2)
      await expect(page.locator('[data-slot="pq-deep-part"][data-tone="warn"]:visible').first()).toBeVisible()
      await expectLayout(page, '[data-slot="pqb-page"]', { touch: vp.touch, label: 'toplu tarama derin satırı' })
      await page.screenshot({ path: `test-results/pqc-deep-bulk-${vp.name}.png`, fullPage: false })
    })
  })
}
