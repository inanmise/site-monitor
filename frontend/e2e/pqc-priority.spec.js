import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, pqcOverviewF2, PQC_TEAM_LONG, PQC_LONG_DOMAIN } from './support/pqcMocks.js'

// 2026-12-12 (kuantum geçişi paket G3): veri hassasiyeti önceliği (eylem listesi sırası, öncelik / HNDL rozetleri),
// takım sıralaması (30 gün önceki puan, süzgeçler). Telefon 390 ve tablet 768 GERÇEK dokunmatik, masaüstü 1280:
// yatay taşma yok, kırpılma yok, dokunma hedefleri ≥ 40 px; takım adları kesilmez.
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]

function overviewG3() {
  const base = pqcOverviewF2()
  const top = [
    { ...base.top[0], data_sensitivity: null, priority: 72, priority_band: 'P1', hndl: false },
    { ...base.top[1], data_sensitivity: 'SECRET', priority: 90, priority_band: 'P1', hndl: true },
  ]
  return {
    ...base,
    by_team: base.by_team.map((r, i) => ({ ...r, hndl_at_risk: [0, 1, 0][i] })),
    team_baseline: { status: 'ok', day: '2026-11-12', days_ago: 30, scores: { 41: 40, 7: 66, none: null } },
    top,
    top_by_priority: [top[1], top[0]],
    sensitivity: { PUBLIC: 0, INTERNAL: 0, CONFIDENTIAL: 0, SECRET: 1, UNKNOWN: 18 },
    hndl: { at_risk: 1, unknown_sensitivity: 4, exposed: 5 },
  }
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
  return root.evaluate((r) => [...r.querySelectorAll('button')]
    .filter((b) => b.offsetParent !== null)
    .map((b) => {
      // görünmez ::after vuruş alanı (HintPopover tetikleri: görünür 32 px, dokunmatikte 40 px) da sayılır
      const after = getComputedStyle(b, '::after')
      const hit = after.position === 'absolute' && after.content !== 'none' ? parseFloat(after.height) || 0 : 0
      return { t: (b.getAttribute('aria-label') || b.textContent || '').trim().slice(0, 40), h: Math.max(b.getBoundingClientRect().height, hit) }
    })
    .filter((x) => x.h < 39))
}

for (const vp of VIEWPORTS) {
  test.describe(`kuantum önceliği (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('eylem listesi öncelik sırası + rozetler; takım sıralaması süzgeçleri; sığar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockPqc(page, { data: overviewG3() })
      await page.goto('/?tab=quantum')
      const root = page.locator('[data-slot="pqp-page"][data-state="ok"]')
      await expect(root).toBeVisible({ timeout: 20_000 })

      // HNDL özeti ve sıra seçici
      await expect(page.locator('[data-slot="pqp-hndl-summary"]')).toHaveAttribute('data-at-risk', '1')
      const actions = page.locator('[data-slot="pqp-actions"]')
      await expect(actions.locator('[data-slot="pqp-action"]').first()).toContainText(PQC_LONG_DOMAIN)
      await actions.locator('[data-slot="pqp-actions-sort"]').getByRole('button', { name: 'Priority' }).click()
      await expect.poll(() => new URL(page.url()).searchParams.get('pqp_sort')).toBe('priority')
      await expect(actions.locator('[data-slot="pqp-action"]').first()).toContainText('odeme.example.com')
      const first = actions.locator('[data-slot="pqp-action"]').first()
      await expect(first.locator('[data-slot="pqp-action-priority"]')).toHaveAttribute('data-band', 'P1')
      await expect(first.locator('[data-slot="pqp-action-hndl"]')).toBeVisible()
      await first.locator('[data-slot="pqp-action-hndl-trigger"]').click()
      await expect(page.getByText('"Harvest now, decrypt later" (HNDL) risk')).toBeVisible()
      await page.keyboard.press('Escape')

      // Takım sıralaması
      const teams = page.locator('[data-slot="pqp-teams"]')
      await teams.locator('[data-slot="pqp-teams-view"]').getByRole('button', { name: 'Ranking' }).click()
      await expect(teams).toHaveAttribute('data-view', 'rank')
      await expect.poll(() => new URL(page.url()).searchParams.get('pqp_tv')).toBe('rank')
      const rank = teams.locator('[data-slot="pqp-rank"]')
      await expect(rank).toHaveAttribute('data-layout', vp.width >= 1280 ? 'table' : 'cards')
      const rows = rank.locator('[data-slot="pqp-rank-row"]')
      await expect(rows).toHaveCount(3)
      await expect(rows.first()).toHaveAttribute('data-team', '')
      await expect(rank.getByText(PQC_TEAM_LONG)).toBeVisible()
      await expect(rank.locator('[data-slot="pqp-rank-row"][data-team="41"]')).toHaveAttribute('data-delta', '12')

      await noPageOverflow(page)
      expect(await clipped(root), 'kırpılan metin').toEqual([])
      if (vp.touch) expect(await smallTargets(root), 'küçük dokunma hedefleri').toEqual([])

      await rank.getByRole('button', { name: 'Most improved' }).click()
      await expect(rank.locator('[data-slot="pqp-rank-row"]').first()).toHaveAttribute('data-team', '41')
      await rank.getByRole('button', { name: 'Below target' }).click()
      await expect(rank.locator('[data-slot="pqp-rank-row"]')).toHaveCount(2)
      await noPageOverflow(page)
      await page.screenshot({ path: `test-results/pqc-priority-${vp.name}.png`, fullPage: true })
    })

    test('eski sunucu: öncelik alanları yok → sıra seçici, rozet ve sıralama çizilmez', async ({ page }) => {
      test.setTimeout(90_000)
      await mockApi(page)
      await mockPqc(page, { data: pqcOverviewF2() })
      await page.goto('/?tab=quantum&pqp_tv=rank&pqp_sort=priority')
      await expect(page.locator('[data-slot="pqp-page"][data-state="ok"]')).toBeVisible({ timeout: 20_000 })
      await expect(page.locator('[data-slot="pqp-actions-sort"]')).toHaveCount(0)
      await expect(page.locator('[data-slot="pqp-action-prio"]')).toHaveCount(0)
      await expect(page.locator('[data-slot="pqp-hndl-summary"]')).toHaveCount(0)
      // puan taşıyan eski sunucu (F2): sıralama görünür ama 30 gün önceki değer "bilinmiyor"
      await expect(page.locator('[data-slot="pqp-rank"]')).toHaveAttribute('data-baseline', 'unknown')
      await expect(page.locator('[data-slot="pqp-rank-row"][data-delta-state="unknown"]')).toHaveCount(3)
      await noPageOverflow(page)
    })
  })
}
