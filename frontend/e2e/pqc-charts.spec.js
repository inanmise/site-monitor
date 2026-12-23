import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc, mockPqcH, pqcOverviewH, pqcOverview, PQC_TEAM_LONG, PQC_LONG_DOMAIN } from './support/pqcMocks.js'

// 2026-12-24 (kuantum geçişi paket H — grafikler): hız ve yetişme, kutucuk kıvılcımı + haftalık değişim, neden etkisi,
// öncelik haritası, takım × seviye ısı haritası, takım puanı eğilimi. Telefon 390 ve tablet 768 GERÇEK dokunmatik,
// masaüstü 1280: grafikler çizilir, yatay taşma yok, kırpılma yok, dokunma hedefleri ≥ 40 px; ısı hücresi Tüm
// Sertifikalar'ı takım + seviyeyle, baloncuk sertifika penceresini açar.
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]
const BUBBLE_DOMAINS = [PQC_LONG_DOMAIN, 'odeme.example.com', 'hesap-ozeti.example.com', 'kart-limit.example.com']

async function noPageOverflow(page) {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
  expect(overflow, 'yatay taşma').toBeLessThanOrEqual(1)
}

/** Kırpılmış metin: kutusundan geniş yaprak öğe (ekran okuyucu metni ve SVG hariç). */
async function clipped(locator) {
  return locator.evaluate((root) => [...root.querySelectorAll('*')]
    .filter((el) => !el.closest('.sr-only') && !el.closest('svg') && el.children.length === 0 && el.textContent.trim())
    .filter((el) => el.scrollWidth - el.clientWidth > 1)
    .map((el) => el.textContent.trim().slice(0, 60)))
}

/** Görünen düğmelerden 39 px'ten alçak olanlar (dokunmatikte ≥ 40 px kuralı). */
async function smallTargets(locator) {
  return locator.evaluate((r) => [...r.querySelectorAll('button')]
    .filter((b) => b.offsetParent !== null && !b.closest('.sr-only'))
    .map((b) => ({ t: (b.getAttribute('aria-label') || b.textContent || '').trim().slice(0, 40), h: b.getBoundingClientRect().height }))
    .filter((x) => x.h < 39))
}

/** Kartın kutusu sayfa genişliğine sığar mı (grafik ve tablolar dahil). */
async function fitsViewport(locator) {
  const vw = await locator.page().evaluate(() => document.documentElement.clientWidth)
  const box = await locator.boundingBox()
  expect(box, 'kart görünür').not.toBeNull()
  expect(box.x, 'kart solda taşmaz').toBeGreaterThanOrEqual(0)
  expect(box.x + box.width, 'kart sağda taşmaz').toBeLessThanOrEqual(vw + 1)
}

for (const vp of VIEWPORTS) {
  test.describe(`kuantum grafikleri (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('grafikler çizilir ve sığar; ısı haritası hücresi takım + seviye süzgecini açar', async ({ page }) => {
      test.setTimeout(150_000)
      const calls = []
      await mockApi(page)
      await mockPqc(page, { data: pqcOverviewH() })
      await mockPqcH(page, { calls })
      await page.goto('/?tab=quantum')
      const root = page.locator('[data-slot="pqp-page"][data-state="ok"]')
      await expect(root).toBeVisible({ timeout: 20_000 })

      // Hız ve yetişme: düz son 4 hafta → yetişmez; üç çizgi + haftalık değişim çubukları
      const pace = page.locator('[data-slot="pqp-pace"]')
      await expect(pace).toHaveAttribute('data-state', 'ok')
      await expect(pace).toHaveAttribute('data-verdict', 'behind')
      await expect(pace.locator('[data-slot="pqp-pace-badge"]')).toHaveText('Behind at this pace')
      await expect(pace.locator('[data-slot="pqp-pace-chart"] .recharts-line')).toHaveCount(3)
      // son 8 hafta düz: boş çubuk grafiği yerine cümle
      await expect(pace.locator('[data-slot="pqp-pace-velocity-flat"]')).toHaveText('The critical certificate count did not change in the last 8 weeks.')

      // Kutucuklar: her seviyede kıvılcım; hazır sertifika bu hafta arttı (iyi yön)
      await expect(page.locator('[data-slot="pqp-tile-spark"]')).toHaveCount(6)
      const ready = page.locator('[data-slot="pqp-tile"][data-level="READY"] [data-slot="pqp-tile-delta"]')
      await expect(ready).toHaveText('+2 this week')
      await expect(ready).toHaveAttribute('data-tone', 'good')

      // Neden etkisi: dört satır, iyileşen ↓
      const impact = page.locator('[data-slot="pqp-impact"]')
      await expect(impact.locator('[data-slot="pqp-impact-row"]')).toHaveCount(4)
      await expect(impact.locator('[data-slot="pqp-impact-row"]').first()).toHaveAttribute('data-reason', 'NO_PQ_KEX')

      // Öncelik haritası: bitişi bilinen dört nokta çizilir, bilinmeyen biri sayılır
      const bubbles = page.locator('[data-slot="pqp-bubbles"]')
      await expect(bubbles).toHaveAttribute('data-count', '4')
      await expect(bubbles.locator('.recharts-scatter-symbol')).toHaveCount(4)
      await expect(bubbles.locator('[data-slot="pqp-bubbles-unplotted"]')).toBeVisible()

      // Takım puanı eğilimi: üç takım çizgisi, 30 günlük okuma
      const scores = page.locator('[data-slot="pqp-team-scores"]')
      await expect(scores).toHaveAttribute('data-state', 'ok')
      await expect(scores.locator('[data-slot="pqp-team-scores-chart"] .recharts-line')).toHaveCount(3)
      // Boşluktan önce tek başına kalan ilk gün görünür nokta olarak çizilir (çizgi parçası yok)
      await expect(scores.locator('[data-slot="pqp-lone-dot"]')).toHaveCount(1)
      // Lejantta her takımın kendi çizgi örneği (renk + kesik): üçüncü takım kesikli — ilk takımla karışmaz
      const legend = scores.locator('[data-slot="pqp-team-legend-line"]')
      await expect(legend).toHaveCount(3)
      expect(await legend.evaluateAll((els) => els.map((e) => e.getAttribute('data-dash')))).toEqual(['solid', 'solid', '6 3'])
      expect(calls[0]).toEqual({ days: '30' })   // kendi kapsam: scope gönderilmez (seri ucuyla aynı)

      await noPageOverflow(page)
      expect(await clipped(root), 'kırpılan metin').toEqual([])
      for (const card of [pace, impact, bubbles, scores]) await fitsViewport(card)
      if (vp.touch) expect(await smallTargets(root), 'küçük dokunma hedefleri').toEqual([])

      // Isı haritası görünümü: gerçek uzunlukta takım adı sığar, sayılı hücre ≥ 40 px
      const teams = page.locator('[data-slot="pqp-teams"]')
      await teams.locator('[data-slot="pqp-teams-view"]').getByRole('button', { name: 'Heatmap' }).click()
      await expect(teams).toHaveAttribute('data-view', 'heat')
      await expect(teams.locator('[data-slot="pqp-heat-row"]')).toHaveCount(3)
      await expect(teams.getByText(PQC_TEAM_LONG)).toBeVisible()
      await noPageOverflow(page)
      expect(await clipped(teams), 'ısı haritasında kırpılan metin').toEqual([])
      await fitsViewport(teams)
      if (vp.touch) expect(await smallTargets(teams), 'ısı haritası dokunma hedefleri').toEqual([])
      await page.screenshot({ path: `test-results/pqc-charts-${vp.name}.png`, fullPage: true })

      await teams.locator('[data-slot="pqp-heat-row"][data-team="41"] [data-slot="pqp-heat-cell"][data-level="CRITICAL"]').click()
      await expect.poll(() => new URL(page.url()).searchParams.get('tab')).toBe('all')
      const q = new URL(page.url()).searchParams
      expect(q.get('c_pq')).toBe('CRITICAL')
      expect(q.get('c_team')).toBe('41')
    })

    test('öncelik haritasında baloncuk sertifika penceresini açar', async ({ page }) => {
      test.setTimeout(120_000)
      await mockApi(page)
      await mockPqc(page, { data: pqcOverviewH() })
      await mockPqcH(page)
      await page.goto('/?tab=quantum')
      await expect(page.locator('[data-slot="pqp-page"][data-state="ok"]')).toBeVisible({ timeout: 20_000 })
      const bubbles = page.locator('[data-slot="pqp-bubbles"]')
      await bubbles.scrollIntoViewIfNeeded()
      const sym = bubbles.locator('.recharts-scatter-symbol').first()
      await expect(sym).toBeVisible()
      await sym.click()
      await expect.poll(() => new URL(page.url()).searchParams.get('tab')).toBe('dashboard')
      const url = new URL(page.url())
      expect(BUBBLE_DOMAINS).toContain(url.searchParams.get('domain'))
      expect(url.searchParams.get('open')).toBe('cert')
    })
  })
}

test.describe('kuantum grafikleri — eski sunucu ve okunamayan seri (1280)', () => {
  test.use({ viewport: { width: 1280, height: 800 } })

  test('puan ucu yok (404) → "bu sürümde yok"; seri okunamaz → hız kartı hata + yeniden dene, kıvılcım yok', async ({ page }) => {
    test.setTimeout(120_000)
    await mockApi(page)
    await mockPqc(page, { data: pqcOverviewH(), seriesStatus: 500 })
    await mockPqcH(page, { status: 404 })
    await page.goto('/?tab=quantum')
    await expect(page.locator('[data-slot="pqp-page"][data-state="ok"]')).toBeVisible({ timeout: 20_000 })
    await expect(page.locator('[data-slot="pqp-team-scores"]')).toHaveAttribute('data-state', 'unsupported')
    const pace = page.locator('[data-slot="pqp-pace"]')
    await expect(pace).toHaveAttribute('data-state', 'failed')
    await expect(page.locator('[data-slot="pqp-tile-spark"]')).toHaveCount(0)
    await expect(page.locator('[data-slot="pqp-tile-delta"]')).toHaveCount(0)
    // seri geri gelince yeniden dene: hız kartı çizilir
    await page.unroute((u) => new URL(u).pathname === '/api/pqc/series')
    await mockPqc(page, { data: pqcOverviewH() })
    await pace.locator('[data-slot="pqp-pace-retry"]').click()
    await expect(pace).toHaveAttribute('data-state', 'ok')
    await noPageOverflow(page)
  })

  test('takım puanı okunamaz → "Tekrar dene" kartı yerinde yeniden okur', async ({ page }) => {
    test.setTimeout(90_000)
    await mockApi(page)
    await mockPqc(page, { data: pqcOverviewH() })
    await mockPqcH(page, { status: 500 })
    await page.goto('/?tab=quantum')
    const scores = page.locator('[data-slot="pqp-team-scores"]')
    await expect(scores).toHaveAttribute('data-state', 'failed', { timeout: 20_000 })
    await expect(scores.locator('[data-slot="pqp-team-scores-failed"]')).not.toContainText('refresh')
    await mockPqcH(page)   // sonradan kaydedilen yol önce eşleşir
    await scores.locator('[data-slot="pqp-team-scores-retry"]').click()
    await expect(scores).toHaveAttribute('data-state', 'ok')
    await expect(scores.locator('[data-slot="pqp-team-scores-chart"] .recharts-line')).toHaveCount(3)
  })

  test('azalan seri: yetişir rozeti, haftalık değişim çubukları çizilir', async ({ page }) => {
    test.setTimeout(90_000)
    await mockApi(page)
    await mockPqc(page, { data: pqcOverviewH() })
    await mockPqcH(page)
    const end = Date.UTC(2026, 11, 11)
    const points = Array.from({ length: 60 }, (_, i) => ({
      day: new Date(end - (59 - i) * 86400000).toISOString().slice(0, 10),
      CRITICAL: 129 - i, RISK: 12, PARTIAL: 4, READY: 18 + i, UNKNOWN: 3, NOT_APPLICABLE: 2,
    }))
    await page.route((u) => new URL(u).pathname === '/api/pqc/series', (route) => route.fulfill({
      status: 200, contentType: 'application/json',
      body: JSON.stringify({ success: true, data: { points, deadline: '2027-03-15', today: '2026-12-11', days: 90,
        collecting_since: points[0].day, scope: 'mine' } }),
    }))
    await page.goto('/?tab=quantum')
    const pace = page.locator('[data-slot="pqp-pace"]')
    await expect(pace).toHaveAttribute('data-state', 'ok', { timeout: 20_000 })
    await expect(pace).toHaveAttribute('data-verdict', 'on_track')
    await expect(pace.locator('[data-slot="pqp-pace-velocity-flat"]')).toHaveCount(0)
    await expect.poll(() => pace.locator('[data-slot="pqp-pace-velocity"] .recharts-bar-rectangle').count()).toBeGreaterThan(5)
    await expect(page.locator('[data-slot="pqp-tile"][data-level="CRITICAL"] [data-slot="pqp-tile-delta"]')).toHaveAttribute('data-tone', 'good')
    await noPageOverflow(page)
    await pace.scrollIntoViewIfNeeded()
    await page.screenshot({ path: 'test-results/pqc-charts-pace-on-track.png', fullPage: true })
  })

  test('alanları taşımayan sunucu: neden etkisi / öncelik haritası / puan eğilimi kartları çizilmez', async ({ page }) => {
    test.setTimeout(90_000)
    await mockApi(page)
    await mockPqc(page, { data: pqcOverview() })
    await page.goto('/?tab=quantum')
    await expect(page.locator('[data-slot="pqp-page"][data-state="ok"]')).toBeVisible({ timeout: 20_000 })
    await expect(page.locator('[data-slot="pqp-pace"]')).toHaveAttribute('data-state', 'ok')
    await expect(page.locator('[data-slot="pqp-impact"]')).toHaveCount(0)
    await expect(page.locator('[data-slot="pqp-bubbles"]')).toHaveCount(0)
    await expect(page.locator('[data-slot="pqp-team-scores"]')).toHaveCount(0)
  })
})
