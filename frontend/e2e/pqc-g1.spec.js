import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, pqcOverview, PQC_TEAM_LONG } from './support/pqcMocks.js'

// 2026-12-12 (kuantum geçişi paket G1 — takip): Kuantum Geçişi sayfasındaki "Haftalık özet" penceresi (takım başına
// aç / kapa, kanal, gün, saat; yalnız değişen alanlar gönderilir) ve Kişisel Panom'daki "Kuantum geçişi" kutusu ile
// "Kritik sertifika (kuantum)" renkli paneli. Telefon 390 ve tablet 768 GERÇEK dokunmatik, masaüstü 1280: yatay taşma
// yok, kırpılma yok, dokunma hedefleri ≥ 40 px; gerçek uzunlukta takım adı.
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]

const PERMS = { 'inventory.list': { view: true }, 'inventory.crud': { view: true, edit: true } }

/** Gelecekteki bir gönderim anı (UTC, saniyesiz): sabit tarih geçmişte kalınca "birazdan" görünüyordu (2026-12-20 saatli bomba). */
function inDays(n) { return new Date(Date.now() + n * 86400000).toISOString().slice(0, 16) + ':00Z' }

function weeklyRow(over = {}) {
  return {
    team_id: 41, team_name: PQC_TEAM_LONG, enabled: false, mail: true, push: true, day: 1, time: '09:00',
    updated_at: null, updated_by: null, next_at: null, last: null, can_edit: true, ...over,
  }
}

function weeklyData() {
  return {
    teams: [
      weeklyRow(),
      weeklyRow({ team_id: 7, team_name: 'Ödeme Sistemleri', enabled: true, day: 5, time: '08:30', next_at: inDays(5),
        last: { week: '2026-12-07', status: 'SENT', reason: null, at: '2026-12-11T05:30:12Z' } }),
      weeklyRow({ team_id: 9, team_name: 'Altyapı ve Ağ Operasyonları Takımı (Kurumsal Uygulamalar)', enabled: true,
        can_edit: false, next_at: inDays(2),
        last: { week: '2026-12-07', status: 'SKIPPED', reason: 'NO_CERTIFICATES', at: '2026-12-07T06:00:03Z' } }),
    ],
    truncated: false, defaults: { day: 1, time: '09:00' }, reasons: [],
  }
}

async function mockWeekly(page, puts) {
  await page.route((u) => new URL(u).pathname.startsWith('/api/pqc/weekly'), async (route) => {
    const req = route.request()
    if (req.method() === 'PUT') {
      const body = JSON.parse(req.postData() || '{}')
      puts.push(body)
      const row = weeklyRow({ ...body, next_at: body.enabled ? inDays(3) : null, changed: true })
      return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: row }) })
    }
    return route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: weeklyData() }) })
  })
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

/** Görünür etkileşimli öğelerden 40 px'ten küçük olanlar (switch / checkbox ::after isabet alanıyla ölçülür). */
async function smallTargets(locator) {
  return locator.evaluate((root) => [...root.querySelectorAll('button, a[href], select, input:not([type=hidden])')]
    .filter((el) => el.offsetParent !== null || el.getAttribute('role') === 'switch')
    .map((el) => {
      const r = el.getBoundingClientRect()
      const after = getComputedStyle(el, '::after')
      let h = r.height
      if (after && after.content !== 'none' && after.position === 'absolute') h = Math.max(h, parseFloat(after.height) || 0)
      const row = el.closest('[data-slot="pqc-wk-mail"], [data-slot="pqc-wk-push"]')
      if (row) h = Math.max(h, row.getBoundingClientRect().height)
      return { t: (el.getAttribute('aria-label') || el.textContent || el.getAttribute('data-slot') || el.tagName).trim().slice(0, 40), h }
    })
    .filter((x) => x.h < 39))
}

for (const vp of VIEWPORTS) {
  test.describe(`kuantum G1 (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('haftalık özet penceresi sığar; açma yalnız değişen alanları gönderir', async ({ page }) => {
      test.setTimeout(120_000)
      const puts = []
      await mockApi(page, { perms: PERMS })
      await mockPqc(page)
      await mockWeekly(page, puts)
      await page.goto('/?tab=quantum')
      await expect(page.locator('[data-slot="pqp-page"][data-state="ok"]')).toBeVisible({ timeout: 20_000 })
      await page.locator('[data-slot="pqp-weekly-open"]').click()

      const list = page.locator('[data-slot="pqc-wk-list"][data-state="ok"]')
      await expect(list).toBeVisible({ timeout: 10_000 })
      await expect(page.locator('[data-slot="pqc-wk-team"]')).toHaveCount(3)
      const dialog = page.getByRole('dialog')
      await expect(dialog.locator('[data-slot="pqc-wk-team-name"]', { hasText: PQC_TEAM_LONG })).toBeVisible()
      await expect(page.locator('[data-slot="pqc-wk-readonly"]')).toHaveCount(1)
      await expect(page.locator('[data-slot="pqc-wk-team"][data-team="7"] [data-slot="pqc-wk-last"]')).toHaveAttribute('data-status', 'SENT')

      await noPageOverflow(page)
      expect(await clipped(dialog), 'kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(dialog), 'küçük dokunma hedefleri').toEqual([])

      // Uzun adlı takımı aç: yalnız `enabled` gider
      const card = page.locator('[data-slot="pqc-wk-team"][data-team="41"]')
      await card.getByRole('switch').click()
      await card.locator('[data-slot="pqc-wk-save"]').click()
      await expect.poll(() => puts.length).toBe(1)
      expect(puts[0]).toEqual({ enabled: true })
      await expect(card).toHaveAttribute('data-enabled', 'true')
      await expect(card.locator('[data-slot="pqc-wk-next"]')).toHaveAttribute('data-kind', 'at')

      // Kanalların ikisi de kapanırsa istemci istek göndermeden uyarır
      await card.locator('[data-slot="pqc-wk-mail"] button[role="checkbox"]').click()
      await card.locator('[data-slot="pqc-wk-push"] button[role="checkbox"]').click()
      await card.locator('[data-slot="pqc-wk-save"]').click()
      await expect(card.getByRole('alert')).toBeVisible()
      expect(puts.length).toBe(1)
      await noPageOverflow(page)
      if (vp.touch) expect(await smallTargets(dialog), 'küçük dokunma hedefleri (hata sonrası)').toEqual([])
      await page.screenshot({ path: `test-results/pqc-g1-weekly-${vp.name}.png`, fullPage: true })
    })

    test('Panom: kuantum kutusu ve kritik paneli sığar, kutucuk Tüm Sertifikalar süzgecini açar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page, {
        perms: PERMS,
        prefs: { dashboard: { v: 1, widgets: [
          { id: 'pqc-summary', type: 'pqc_summary', size: 'md' },
          { id: 'pqc-critical', type: 'stat_pqc_critical', size: 'sm' },
        ] } },
      })
      await mockPqc(page, { data: pqcOverview() })
      await page.goto('/?tab=mydash')
      const summary = page.locator('[data-slot="mydash-widget"][data-type="pqc_summary"]')
      const stat = page.locator('[data-slot="mydash-widget"][data-type="stat_pqc_critical"]')
      await expect(summary).toBeVisible({ timeout: 20_000 })
      await expect(summary.locator('[data-slot="mydash-pqc-days"]')).toBeVisible()
      await expect(summary).toHaveAttribute('data-tone', 'danger')
      await expect(stat.locator('[data-slot="mydash-stat-value"]')).toHaveText('3')
      await noPageOverflow(page)
      expect(await clipped(summary), 'kırpılan metin (kutu)').toEqual([])
      expect(await clipped(stat), 'kırpılan metin (panel)').toEqual([])
      if (vp.touch) {
        expect(await smallTargets(summary), 'küçük dokunma hedefleri (kutu)').toEqual([])
        expect(await smallTargets(stat), 'küçük dokunma hedefleri (panel)').toEqual([])
      }
      await page.screenshot({ path: `test-results/pqc-g1-mydash-${vp.name}.png`, fullPage: true })

      await summary.locator('[data-slot="mydash-pqc-critical"]').click()
      await expect.poll(() => new URL(page.url()).searchParams.get('tab')).toBe('all')
      expect(new URL(page.url()).searchParams.get('c_pq')).toBe('CRITICAL')
    })
  })
}
