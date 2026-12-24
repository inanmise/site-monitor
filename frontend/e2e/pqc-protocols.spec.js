import { test, expect } from '@playwright/test'
import { MONITORS, mockApi } from './support/monitorMocks.js'
import { mockPqc, PQC_TEAM_LONG } from './support/pqcMocks.js'

// 2026-12-24 (kuantum geçişi paket K-B — SSH ve e-posta sunucuları): toplu taramada `ssh://` / `mx:` girişleri, protokol
// sonuç bölümü, tedarikçi listesinde protokol satırları ve port 22 izlemesinin İSTENİNCE çalışan SSH denetimi penceresi.
// Telefon 390 ve tablet 768 GERÇEK dokunmatik, masaüstü 1280: yatay taşma yok, kırpılma yok, dokunma hedefleri ≥ 40 px;
// uzun gerçekçi MX / sunucu / algoritma adları sarılır. API taklit edilir.
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]

const LIMITS = { max_hosts: 200, max_input_chars: 20000, per_hour: 10, deadline_seconds: 900, host_cap_seconds: 90,
  keep_days: 30, watch_max_per_team: 200 }
const LONG_MX = 'mx-birincil-posta-gecidi-istanbul-veri-merkezi-01.posta.kurumsal-ornek-holding.example.com'
const LONG_SSH = 'sftp-dosya-aktarim-sunucusu-yedek-bolge-2.tedarikci-entegrasyon.example.net'
const KEX = ['mlkem768x25519-sha256', 'sntrup761x25519-sha512@openssh.com', 'curve25519-sha256', 'curve25519-sha256@libssh.org',
  'ecdh-sha2-nistp256', 'ecdh-sha2-nistp384', 'diffie-hellman-group-exchange-sha256', 'diffie-hellman-group16-sha512',
  'diffie-hellman-group14-sha1', 'kex-strict-s-v00@openssh.com']

function tls(i, host) {
  return { i, host, port: 443, status: 'ok', level: 'READY', reasons: [], tls13: true, pq_kex: 'SUPPORTED',
    pq_group: 'X25519MLKEM768', chrome_p256: 'OK', issuer_cn: 'Kurumsal Sertifika Otoritesi Genel Amaçlı Ara CA G2',
    not_after: '2027-06-01T00:00:00Z', days_remaining: 170, key_alg: 'EC', key_size: 256, error: null }
}
function ssh(i, host, over = {}) {
  return { i, kind: 'ssh', host, port: 22, status: 'ok', ssh_verdict: 'PQ_HYBRID', ssh_failure: null,
    software: 'OpenSSH_9.6p1 Ubuntu-3ubuntu13.5', proto_version: '2.0', kex: KEX,
    pq_kex: ['mlkem768x25519-sha256', 'sntrup761x25519-sha512@openssh.com'],
    host_keys: ['rsa-sha2-512', 'rsa-sha2-256', 'ecdsa-sha2-nistp256', 'ssh-ed25519'], weak: ['diffie-hellman-group14-sha1'],
    via: 'direct', elapsed_ms: 42, ...over }
}
function mail(i, host, over = {}) {
  return { i, kind: 'mail', host, port: 25, status: 'ok', mail_verdict: 'PARTIAL', mail_failure: null,
    mx_hosts: [
      { host: LONG_MX, verdict: 'PQ_HYBRID', failure: null, tls13: true, group: 'X25519MLKEM768', elapsed_ms: 310 },
      { host: 'mx2.posta.kurumsal-ornek-holding.example.com', verdict: 'CLASSIC_ONLY', failure: null, tls13: true, group: 'x25519', elapsed_ms: 280 },
      { host: 'mx3-yedek.posta.kurumsal-ornek-holding.example.com', verdict: 'UNKNOWN', failure: 'STARTTLS', tls13: null, group: null, elapsed_ms: 900 },
    ],
    mx_total: 3, mx_truncated: false, mx_measured: 2, elapsed_ms: 1490, ...over }
}

const RESULTS = [
  tls(1, 'web.kurumsal-ornek-holding.example.com'),
  ssh(2, LONG_SSH),
  ssh(3, 'eski-atlama.example.org', { status: 'error', ssh_verdict: 'UNKNOWN', ssh_failure: 'CONNECT', software: null, proto_version: null,
    kex: [], pq_kex: [], host_keys: [], weak: [] }),
  ssh(4, 'klasik.example.org', { ssh_verdict: 'CLASSIC_ONLY', pq_kex: [], kex: KEX.slice(2) }),
  mail(5, 'kurumsal-ornek-holding.example.com'),
]

function scan(over = {}) {
  return { id: 7, owner_name: 'Ayşe Yılmaz', status: 'DONE', end_reason: null, use_proxy: false, total: 5, done: 5,
    invalid_count: 0, cancel_requested: false, created_at: '2026-12-24T09:00:00Z', finished_at: '2026-12-24T09:01:00Z',
    heartbeat_age_ms: 0, levels: { READY: 1 }, protocols: { ssh: { PQ_HYBRID: 1, CLASSIC_ONLY: 1, UNKNOWN: 1 }, mail: { PARTIAL: 1 } }, ...over }
}

function watchHosts() {
  const days = (verdictAt, kind) => Array.from({ length: 30 }, (_, k) => {
    const d = new Date(Date.UTC(2026, 10, 25 + k))
    return { day: d.toISOString().slice(0, 10), status: 'OK', verdict: verdictAt(k), kind }
  })
  return [
    { id: 1, team_id: 5, team_name: PQC_TEAM_LONG, host: LONG_SSH, port: 22, kind: 'ssh', use_proxy: false,
      note: 'Dosya aktarım tedarikçisi — sözleşme yenilemesinde ML-KEM anahtar değişimi istendi',
      created_at: '2026-11-01T08:00:00Z', created_by_name: 'Mehmet Demir (Dijital Kanallar / Uzman)',
      last_scan_at: '2026-12-24T04:00:00Z', last_status: 'OK', last_level: null, last_verdict: 'CLASSIC_ONLY',
      last: { kind: 'ssh', status: 'ok', ssh_verdict: 'CLASSIC_ONLY', ssh_failure: null },
      history: days((k) => (k < 20 ? 'PQ_HYBRID' : 'CLASSIC_ONLY'), 'ssh'),
      change: { day: '2026-12-15', from: 'PQ_HYBRID', to: 'CLASSIC_ONLY', direction: 'worse', kind: 'ssh' }, can_edit: true },
    { id: 2, team_id: 5, team_name: PQC_TEAM_LONG, host: 'kurumsal-ornek-holding.example.com', port: 25, kind: 'mail', use_proxy: false,
      note: null, created_at: '2026-12-11T08:00:00Z', created_by_name: 'Ayşe Yılmaz',
      last_scan_at: '2026-12-24T04:01:00Z', last_status: 'OK', last_level: null, last_verdict: 'UNKNOWN',
      last: { kind: 'mail', status: 'ok', mail_verdict: 'UNKNOWN', mail_failure: 'MX_LOOKUP_FAILED' },
      history: days(() => 'UNKNOWN', 'mail'), change: null, can_edit: true },
    { id: 3, team_id: 5, team_name: PQC_TEAM_LONG, host: 'odeme.example.net', port: 443, kind: 'tls', use_proxy: false,
      note: null, created_at: '2026-12-11T08:00:00Z', created_by_name: 'Ayşe Yılmaz',
      last_scan_at: '2026-12-24T04:02:00Z', last_status: 'OK', last_level: 'READY', last_verdict: null,
      last: tls(0, 'odeme.example.net'), history: [{ day: '2026-12-24', status: 'OK', level: 'READY' }], change: null, can_edit: true },
  ]
}

async function mockBulk(page) {
  await page.route((u) => new URL(u).pathname === '/api/pqc/bulk-scans', (route) =>
    route.fulfill({ json: { success: true, data: { scans: [scan()], limits: LIMITS, can_start: true } } }))
  await page.route((u) => new URL(u).pathname === '/api/pqc/bulk-scans/7', (route) =>
    route.fulfill({ json: { success: true, data: { scan: scan(), results: RESULTS, last_id: 5, complete: true, not_scanned: [] } } }))
  await page.route((u) => new URL(u).pathname === '/api/pqc/watch', (route) =>
    route.fulfill({ json: { success: true, data: { today: '2026-12-24', history_days: 30, max_per_team: 200,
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
  test.describe(`kuantum SSH ve e-posta sunucuları (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('toplu tarama: ssh:// / mx: önizlemesi ve protokol sonuçları sığar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockPqc(page)
      await mockBulk(page)
      await page.goto('/?tab=quantum&pqp_view=bulk')
      const root = page.locator('[data-slot="pqb-page"]')
      await expect(root.locator('[data-slot="pqb-text"]')).toBeVisible({ timeout: 20_000 })
      await root.locator('[data-slot="pqb-text"]').fill(`web.example.com\nssh://${LONG_SSH}\nmx:kurumsal-ornek-holding.example.com\njump.example.org:22`)
      const counts = root.locator('[data-slot="pqb-kind-counts"]')
      await expect(counts).toHaveAttribute('data-tls', '1')
      await expect(counts).toHaveAttribute('data-ssh', '2')
      await expect(counts).toHaveAttribute('data-mail', '1')
      await expect(root.locator('[data-slot="pqb-ssh-note"]')).toBeVisible()
      await expect(root.locator('[data-slot="pqb-mail-note"]')).toBeVisible()
      await noPageOverflow(page)
      expect(await clipped(root), 'kırpılan metin (önizleme)').toEqual([])

      // son taramadaki karışık sonuç: TLS bölümü + protokol bölümü
      await expect(root.locator('[data-slot="pqb-recent-proto"]')).toHaveCount(4)
      await root.locator('[data-slot="pqb-recent-row"]').first().click()
      const proto = page.locator('[data-slot="pqp-proto"]')
      await expect(proto).toBeVisible({ timeout: 20_000 })
      // TLS sonucu: geniş ekranda tablo satırı, darda kart
      const tlsSlot = vp.width >= 1280 ? 'pqb-row' : 'pqb-card'
      await expect(page.locator(`[data-slot="${tlsSlot}"]`)).toHaveCount(1)
      const layout = vp.width >= 1280 ? 'pqp-proto-table' : 'pqp-proto-cards'
      await expect(proto.locator(`[data-slot="${layout}"]`)).toBeVisible()
      const protoSlot = vp.width >= 1280 ? 'pqp-proto-row' : 'pqp-proto-card'
      await expect(proto.locator(`[data-slot="${protoSlot}"]`)).toHaveCount(4)
      // bilinmeyen asla yeşil değil; ölçülemeyen nedeni yazılır
      const unknown = proto.locator(`[data-slot="${protoSlot}"][data-verdict="UNKNOWN"]`)
      await expect(unknown.locator('[data-slot="pqp-proto-problem"]')).toBeVisible()
      expect(await unknown.locator('[data-slot="pqp-proto-verdict"]').getAttribute('class')).not.toMatch(/success/)
      // uzun MX adı tam görünür
      await expect(proto.getByText(LONG_MX).first()).toBeVisible()
      await expect(proto.locator('[data-slot="pqp-proto-mx-row"]')).toHaveCount(3)
      // karar çipi süzer
      await proto.locator('[data-slot="pqp-proto-chip"][data-verdict="CLASSIC_ONLY"]').click()
      await expect(proto.locator(`[data-slot="${protoSlot}"]`)).toHaveCount(1)
      await proto.locator('[data-slot="pqp-proto-chip"][data-verdict="all"]').click()
      await expect(proto.locator(`[data-slot="${protoSlot}"]`)).toHaveCount(4)
      await noPageOverflow(page)
      expect(await clipped(root), 'kırpılan metin (sonuçlar)').toEqual([])
      if (vp.touch) expect(await smallTargets(root), 'küçük dokunma hedefleri').toEqual([])
      await page.screenshot({ path: `test-results/pqc-protocols-bulk-${vp.name}.png`, fullPage: true })
    })

    test('tedarikçi listesi: SSH / e-posta satırları, protokol kutucukları sığar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockPqc(page)
      await mockBulk(page)
      await page.goto('/?tab=quantum&pqp_view=watch')
      const root = page.locator('[data-slot="pqw-page"][data-state="ok"]')
      await expect(root).toBeVisible({ timeout: 20_000 })
      await expect(root.locator('[data-slot="pqw-tile"][data-key="proto-CLASSIC_ONLY"]')).toBeVisible()
      const rowSlot = vp.width >= 1280 ? 'pqw-row' : 'pqw-card'
      const sshRow = root.locator(`[data-slot="${rowSlot}"][data-kind="ssh"]`)
      await expect(sshRow.locator('[data-slot="pqp-proto-kind"]')).toBeVisible()
      await expect(sshRow.locator('[data-slot="pqw-change"]')).toHaveAttribute('data-dir', 'worse')
      await expect(sshRow.locator('[data-slot="pqw-cell"][data-verdict="CLASSIC_ONLY"]')).toHaveCount(10)
      const mailLast = root.locator(`[data-slot="${rowSlot}"][data-kind="mail"] [data-slot="pqw-last"]`)
      await expect(mailLast).toHaveAttribute('data-state', 'unmeasured')
      await expect(mailLast.locator('[data-slot="pqw-last-failure"]')).toBeVisible()
      await expect(root.getByText(LONG_SSH).first()).toBeVisible()
      await expect(root.locator('[data-slot="pqw-add-host-hint"]')).toBeVisible()
      const layout = vp.width >= 1280 ? 'pqw-table' : 'pqw-cards'
      await expect(page.locator(`[data-slot="${layout}"]`)).toBeVisible()
      await noPageOverflow(page)
      expect(await clipped(root), 'kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(root), 'küçük dokunma hedefleri').toEqual([])
      await page.screenshot({ path: `test-results/pqc-protocols-watch-${vp.name}.png`, fullPage: true })
    })

    test('port 22 izlemesi: SSH denetimi istenince koşar, sonuç pencereye sığar', async ({ page }) => {
      test.setTimeout(120_000)
      const ports = MONITORS.port.map((m) => (m.id === 103 ? { ...m, host: LONG_SSH, name: LONG_SSH, can_check: true } : m))
      await mockApi(page, { monitors: { ...MONITORS, port: ports } })
      let calls = 0
      await page.route((u) => new URL(u).pathname === '/api/monitoring/port/103/ssh-pq', (route) => {
        calls += 1
        return route.fulfill({ json: { success: true, data: { ...ssh(0, LONG_SSH), checked_at: '2026-12-24T10:00:00Z', monitor_id: 103 } } })
      })
      await page.goto('/?tab=port&monitor=103')
      const open = page.locator('[data-slot="sshpq-open"]')
      await expect(open).toBeVisible({ timeout: 20_000 })
      if (vp.touch) {
        const box = await open.boundingBox()
        expect(box.height, 'SSH denetimi düğmesi dokunmatikte ≥ 40 px').toBeGreaterThanOrEqual(39)
      }
      await open.click()
      const dlg = page.locator('[role="dialog"]:has([data-slot="sshpq-dialog"])')
      await expect(dlg.locator('[data-slot="sshpq-dialog"]')).toHaveAttribute('data-phase', 'idle')
      // açılışta kendiliğinden bağlanmaz; kimlik doğrulama yapılmadığını söyler
      await expect(dlg.locator('[data-slot="sshpq-intro"]')).toBeVisible()
      expect(calls, 'pencere açılınca istek gitmez').toBe(0)
      await dlg.locator('[data-slot="sshpq-run"]').click()
      const result = dlg.locator('[data-slot="sshpq-result"]')
      await expect(result).toHaveAttribute('data-verdict', 'PQ_HYBRID')
      expect(calls).toBe(1)
      await expect(result.locator('[data-slot="sshpq-software"]')).toBeVisible()
      await expect(result.locator('[data-slot="sshpq-weak"]')).toBeVisible()
      await page.waitForTimeout(300)
      const box = await dlg.boundingBox()
      expect(box.x, 'pencere solda taşıyor').toBeGreaterThanOrEqual(-1)
      expect(box.x + box.width, 'pencere sağda taşıyor').toBeLessThanOrEqual(vp.width + 1)
      const body = dlg.locator('[data-slot="modal-shell-body"]').first()
      if (await body.count()) {
        const hScroll = await body.evaluate((el) => el.scrollWidth - el.clientWidth)
        expect(hScroll, 'pencere gövdesi yatay kayıyor').toBeLessThanOrEqual(1)
      }
      await noPageOverflow(page)
      expect(await clipped(dlg), 'kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(dlg), 'küçük dokunma hedefleri').toEqual([])
      await page.screenshot({ path: `test-results/pqc-protocols-sshpq-${vp.name}.png`, fullPage: true })
    })
  })
}
