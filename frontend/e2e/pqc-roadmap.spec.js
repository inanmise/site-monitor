import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, pqcOverview, PQC_LONG_DOMAIN, PQC_TEAM_LONG } from './support/pqcMocks.js'
import { mockReminders } from './support/reminderMocks.js'
import { VIEWPORTS, checkLayout } from './support/layoutAudit.js'

// 2026-12-31 (kuantum geçişi paket K-D): yol haritası kartı (kilometre taşları + kaynak + sayı), iç hedef gün, kabul
// edilmiş risk kartı + kayıt defteri + istisna penceresi, takım hızı rozeti ve CRITICAL satırdan "Hatırlatma oluştur"
// (Hatırlatmalar penceresi önceden dolu açılır). Telefon 390 ve tablet 768 GERÇEK dokunmatik, dizüstü 1280: yatay taşma
// yok, kırpılan ad yok, dokunma hedefleri ≥ 40 px.
const PERMS = {
  'inventory.list': { view: true, edit: false },
  'inventory.crud': { view: true, edit: true },
  'reminders.read': { view: true, edit: false },
  'reminders.manage': { view: true, edit: true },
}
const SRC = 'https://example.org/kaynak'

function kdOverview() {
  return pqcOverview({
    target_date: '2026-12-31', internal_target_date: '2026-12-31', target_days_left: 20, target_source: 'internal',
    timeline: {
      today: '2026-12-11',
      milestones: [
        { key: 'LIFETIME_200', date: '2026-03-15', precision: 'DAY', in_force: true, days_left: -271, source_url: SRC,
          count: 10, unknown: 2, accepted: 0, considered: 34 },
        { key: 'CHROME_P256_CA', date: '2027-03-15', precision: 'DAY', in_force: false, days_left: 94, source_url: SRC,
          count: 3, unknown: 1, accepted: 1, considered: 40 },
        { key: 'LIFETIME_100', date: '2027-03-15', precision: 'DAY', in_force: false, days_left: 94, source_url: SRC,
          count: null, unknown: null, accepted: null, considered: null },
        { key: 'EU_CRITICAL_2030', date: '2030-12-31', precision: 'YEAR_END', in_force: false, days_left: 1481, source_url: SRC,
          count: 0, unknown: 0, accepted: 0, considered: 40 },
        { key: 'NIST_DISALLOW', date: '2035-12-31', precision: 'YEAR_END', in_force: false, days_left: 3307, source_url: SRC,
          count: 12, unknown: 3, accepted: 1, considered: 40 },
      ],
    },
    accepted_risk: {
      count: 1, expired: 1, no_longer_needed: 0, by_level: { CRITICAL: 1 }, items_total: 2,
      items: [
        { inventory_id: 5, domain: PQC_LONG_DOMAIN, port: 443, team_id: 41, team_name: PQC_TEAM_LONG, level: 'CRITICAL',
          owner_name: 'Ayşe Yılmaz Uzunsoyadlıoğlu (Dijital Kanallar / Uygulama Destek Uzmanı)', owner_active: true,
          end_date: '2027-06-30' },
        { inventory_id: 6, domain: 'odeme.example.com', port: 8443, team_id: 7, team_name: 'Ödeme Sistemleri', level: 'RISK',
          owner_name: 'Mehmet Demir', owner_active: false, end_date: '2026-12-01' },
      ],
    },
    team_pace: {
      status: 'ok', min_days: 14,
      teams: {
        41: { verdict: 'behind', critical: 2, needed_per_week: 0.7, actual_per_week: 0.1, history_days: 30 },
        7: { verdict: 'collecting', critical: 1, history_days: 5 },
      },
    },
    by_team: pqcOverview().by_team.map((r) => ({ ...r, accepted: r.team_id === 41 ? 1 : 0 })),
  })
}

const REG = {
  today: '2026-12-11', truncated: false, counts: { active: 1, expired: 1, total: 2 },
  items: [
    { inventory_id: 5, version: 0, domain: PQC_LONG_DOMAIN, port: 443, team_id: 41, team_name: PQC_TEAM_LONG, level: 'CRITICAL',
      reason: 'Tedarikçi cihaz yazılımı ECDSA P-384 zincirini Şubat sonuna kadar desteklemiyor; geçiş planı onaylandı.',
      owner_user_id: '9f0c1d2e-0000-4000-8000-000000000001', owner_name: 'Ayşe Yılmaz Uzunsoyadlıoğlu (Dijital Kanallar)',
      owner_active: true, end_date: '2027-06-30', can_edit: true, created_by_name: 'admin', created_at: '2026-12-01T09:00:00Z' },
    { inventory_id: 6, version: 2, domain: 'odeme.example.com', port: 8443, team_id: 7, team_name: 'Ödeme Sistemleri', level: 'RISK',
      reason: 'Eski istemciler.', owner_user_id: null, owner_name: 'Mehmet Demir', owner_active: false, end_date: '2026-12-01',
      can_edit: true },
  ],
}

async function boot(page) {
  await page.addInitScript(() => {
    try {
      localStorage.setItem('site-monitor-lang', 'tr')
      sessionStorage.setItem('sm.gaps.prompted', 'admin')
    } catch { /* depolama yok */ }
  })
  await mockApi(page, { perms: PERMS })
  await mockReminders(page)
  await mockPqc(page, { data: kdOverview() })
  await page.route((u) => new URL(u).pathname === '/api/pqc/target', (route) => route.fulfill({
    status: 200, contentType: 'application/json',
    body: JSON.stringify({ success: true, data: { target_date: '2026-12-31', internal_target_date: '2026-12-31', deadline: '2027-03-15' } }),
  }))
  await page.route((u) => new URL(u).pathname === '/api/pqc/exceptions', (route) => route.fulfill({
    status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: REG }),
  }))
  await page.route((u) => /^\/api\/teams\/\d+\/members$/.test(new URL(u).pathname), (route) => route.fulfill({
    status: 200, contentType: 'application/json',
    body: JSON.stringify({ success: true, data: { members: [
      { id: '9f0c1d2e-0000-4000-8000-000000000001', display_name: 'Ayşe Yılmaz Uzunsoyadlıoğlu (Dijital Kanallar)', active: true },
    ] } }),
  }))
  await page.goto('/?tab=quantum')
}

for (const vp of VIEWPORTS) {
  test.describe(`Kuantum yol haritası (K-D) — ${vp.name}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('yol haritası, iç hedef, kabul edilmiş risk, takım hızı ve hatırlatma', async ({ page }) => {
      const pageErrors = []
      page.on('pageerror', (e) => pageErrors.push(e.message))
      await boot(page)
      const road = page.locator('[data-slot="pqp-roadmap"]')
      await expect(road).toBeVisible()
      await expect(road.locator('[data-slot="pqp-road-item"]')).toHaveCount(5)
      // Sayısı bilinmeyen taş "—" ve gri; temiz ancak tam bilinen taş yeşil olabilir
      const unknownRow = road.locator('[data-slot="pqp-road-item"][data-key="LIFETIME_100"]')
      await expect(unknownRow).toHaveAttribute('data-tone', 'unknown')
      await expect(unknownRow.locator('[data-slot="pqp-road-count"]')).toHaveAttribute('data-known', 'false')
      await expect(road.locator('[data-slot="pqp-road-item"][data-key="LIFETIME_200"]')).toHaveAttribute('data-in-force', 'true')
      await expect(road.locator('[data-slot="pqp-road-source"]').first()).toHaveAttribute('rel', /noopener/)
      await expect(page.locator('[data-slot="pqp-days"]')).toHaveAttribute('data-target', 'internal')
      await expect(page.locator('[data-slot="pqp-target-date"]')).toBeVisible()
      await checkLayout(page, `kd-roadmap-${vp.name}`, '[data-slot="pqp-roadmap"]')

      const accepted = page.locator('[data-slot="pqp-accepted"]')
      await expect(accepted).toHaveAttribute('data-state', 'ok')
      await expect(accepted.locator('[data-slot="pqp-accepted-count"]')).toHaveText('1')
      await expect(accepted.locator('[data-slot="pqp-accepted-expired"]')).toBeVisible()
      await checkLayout(page, `kd-accepted-${vp.name}`, '[data-slot="pqp-accepted"]')

      const pace = page.locator('[data-slot="pqp-team-pace"]').first()
      await expect(pace).toBeVisible()
      await expect(page.locator('[data-slot="pqp-team-pace"][data-tone="success"]')).toHaveCount(0)
      if (vp.touch) {
        // K-D inceleme: rozetin dokunma tetiği dokunmatikte görünür olarak en az 40 px
        const box = await pace.locator('xpath=ancestor::button[1]').boundingBox()
        expect(box && box.height, 'takım hızı rozeti tetiği').toBeGreaterThanOrEqual(40)
      }

      // Kayıt defteri
      await accepted.locator('[data-slot="pqp-accepted-open"]').click()
      const reg = page.locator('[data-slot="pqx-register"]')
      expect(pageErrors, pageErrors.join(' | ')).toEqual([])
      await expect(reg).toHaveAttribute('data-state', 'ok')
      await expect(reg.locator('[data-slot="pqx-reg-item"]')).toHaveCount(2)
      await checkLayout(page, `kd-register-${vp.name}`, '[role="dialog"]')
      await page.keyboard.press('Escape')
      await expect(reg).toHaveCount(0)

      // İstisna penceresi (eylem listesindeki CRITICAL satır)
      const accept = page.locator('[data-slot="pqp-action-accept"]').first()
      await accept.scrollIntoViewIfNeeded()
      await checkLayout(page, `kd-actions-${vp.name}`, '[data-slot="pqp-action"]')
      await accept.click()
      const dlg = page.locator('[data-slot="pqx-dialog"]')
      await expect(dlg).toBeVisible()
      await expect(dlg.locator('[data-slot="pqx-owner"]')).toBeEnabled()
      await checkLayout(page, `kd-exception-${vp.name}`, '[role="dialog"]')
      await page.keyboard.press('Escape')
      await expect(dlg).toHaveCount(0)

      // Hatırlatma: CRITICAL satırda var, RISK satırında yok; pencere önceden dolu açılır
      const remind = page.locator('[data-slot="pqc-reminder-open"]')
      await expect(remind).toHaveCount(1)
      await remind.scrollIntoViewIfNeeded()
      await remind.click()
      const rd = page.locator('[data-slot="rm-dialog"]')
      await expect(rd).toBeVisible()
      await expect(rd).toHaveAttribute('data-mode', 'new')
      await expect(rd.locator('[data-slot="rm-f-title"]')).toHaveValue(new RegExp(`^${PQC_LONG_DOMAIN.replace(/\./g, '\\.')}`))
      await expect(rd.locator('[data-slot="rm-f-url"]')).toHaveValue(/tab=dashboard/)
      await checkLayout(page, `kd-reminder-${vp.name}`, '[role="dialog"]')
    })
  })
}
