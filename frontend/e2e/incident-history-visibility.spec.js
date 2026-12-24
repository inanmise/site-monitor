// Olay & Hata Geçmişi — "Görünürlük" paketi (2026-12-24). Gerçek tarayıcıda 390 (dokunmatik) / 768 (dokunmatik) / 1280:
//  1) analiz bölümü varsayılan AÇIK; ayrıntılı döküm kendi kartında; trend kartında Günlük | Aylık anahtarı — aylık 12 ay
//     çizilir, ay seçici listeyi o ayla süzer (since / until), seçili ay çipi temizlenebilir;
//  2) olay formunun her alanında yardım simgesi ("Yardım: <alan adı>") — dokunmatikte ≥ 40 px, tıklayınca açıklama açılır;
//  3) aksiyonlar görünümünün başında açık aksiyon analizi (uzun müdürlük / takım adlarıyla) + ana sayfadaki giriş kutucuğu.
// Bölgeler ekrana sığar, metin kırpılmaz, dokunmatik hedefler ≥ 40 px, sayfa yatay kaymaz. API mock'lu, saat sabit.
import { test, expect } from '@playwright/test'

const NOW = new Date('2026-12-24T09:00:00Z')
const TEAM = 'Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi (Kanal Yönetimi)'
const TEAM_B = 'Kurumsal Ödeme Sistemleri ve Uzun Adlı Operasyon Destek Birimi — İkinci Takım'
const LONG_DIR = 'Dijital Kanallar ve Mobil Bankacılık Uygulama Geliştirme Müdürlüğü (Teknoloji / Kanal Yönetimi Direktörlüğü)'
const ROW = Object.freeze({
  id: 9, version: 2, title: 'Ödeme servisinde gecikme — kart işlemleri yavaş yanıt veriyor',
  occurred_at: '2026-11-19T07:00:00', detected_at: '2026-11-19T07:10:00', resolved_at: '2026-11-19T09:00:00',
  severity: 'HIGH', status: 'RESOLVED', category: 'APPLICATION', team_id: 5, team_name: TEAM,
  error_code: '', function_code: '', channel_code: '', service: '', channel: '', affected_services: '', problem_types: '',
  affected_app: '', affected_systems: '', affected_customers: null, affected_transactions: null, sla_breached: false,
  error_budget_burn_pct: null, duration_minutes: 120, runbook_url: null, tags: '', tech_error_count: null,
  outage_related: null, outage_id: null, created_by: 'demo', created_at: '2026-11-19T09:20:00', updated_by: 'demo',
  updated_at: '2026-11-19T09:20:00', can_edit: true, markdown_omitted: true,
})
/** Son 30 günün günlük satırları (günlük trend). */
const DAILY = [
  { day: '2026-12-20', count: 2, critical: 0, high: 2, medium: 0, low: 0 },
  { day: '2026-12-05', count: 1, critical: 1, high: 0, medium: 0, low: 0 },
]
/** 12 aylık pencerenin günlük satırları (aylık trend tarayıcıda aya katlanır). */
const MONTHLY_DAILY = [
  { day: '2026-03-15', count: 4, critical: 1, high: 2, medium: 1, low: 0 },
  { day: '2026-07-02', count: 1, critical: 0, high: 0, medium: 1, low: 0 },
  { day: '2026-11-20', count: 3, critical: 0, high: 2, medium: 0, low: 1 },
  ...DAILY,
]

function openSeries(months) {
  const days = []
  const start = Date.UTC(2026, 11, 24) - 29 * 86400000
  for (let i = 0; i < 30; i++) days.push(new Date(start + i * 86400000).toISOString().slice(0, 10))
  const a = days.map((_, i) => 3 + (i % 4))
  const b = days.map((_, i) => 1 + (i % 2))
  return {
    months, from: days[0], to: days[days.length - 1], days,
    open: a.map((v, i) => v + b[i]), open_now: a[a.length - 1] + b[b.length - 1],
    teams: [
      { key: '5', team_id: 5, team_name: TEAM, open: a, open_now: a[a.length - 1] },
      { key: '6', team_id: 6, team_name: TEAM_B, open: b, open_now: b[b.length - 1] },
    ],
    teams_total: 2, teams_folded: 0,
    close_time: {
      months: [
        { month: '2026-10', resolved: 4, mean_days: 21.5, median_days: 18 },
        { month: '2026-11', resolved: 0, mean_days: null, median_days: null },
        { month: '2026-12', resolved: 2, mean_days: 9, median_days: 9 },
      ],
      overall: { resolved: 6, mean_days: 17.3, median_days: 14 }, teams: [], teams_total: 0, unknown_duration: 0,
    },
    over: {
      threshold: 50, count_total: 3,
      by_directorate: [
        { key: '11', name: LONG_DIR, count: 2, mean_age_days: 72, max_age_days: 94, teams: [TEAM, TEAM_B], teams_total: 2 },
        { key: 'unknown', name: null, count: 1, mean_age_days: 55, max_age_days: 55, teams: [], teams_total: 0 },
      ],
      items: [
        { action_id: 1, title: 'Sertifika yenileme sürecinin otomatikleştirilmesi ve uzun adlı yenileme kontrol listesinin güncellenmesi',
          status: 'OPEN', due_date: '2026-10-01', overdue: true, age_days: 94, owner_name: 'Ayşe Yılmaz (Dijital Kanallar / Kıdemli Uzman)',
          incident_id: 9, incident_title: ROW.title, incident_occurred_at: '2026-09-21T08:00:00Z',
          team_id: 5, team_name: TEAM, directorate_key: '11', directorate_name: LONG_DIR },
        { action_id: 2, title: 'İzleme eşiğinin gözden geçirilmesi', status: 'IN_PROGRESS', due_date: null, overdue: false, age_days: 51,
          incident_id: 9, incident_title: ROW.title, incident_occurred_at: '2026-11-03T08:00:00Z',
          team_id: 6, team_name: TEAM_B, directorate_key: '11', directorate_name: LONG_DIR },
        { action_id: 3, title: 'Runbook güncellemesi', status: 'OPEN', due_date: null, overdue: false, age_days: 55,
          team_id: null, team_name: null, directorate_key: 'unknown', directorate_name: null },
      ],
      items_total: 3, truncated: false,
    },
    rows_read: 120, capped: false, estimated_end: 0, undated: 0,
  }
}

let listQueries = []
let monthlyCalls = 0
let seriesQueries = []

async function mock(page, { analysisOpen } = {}) {
  listQueries = []
  monthlyCalls = 0
  seriesQueries = []
  await page.addInitScript((open) => {
    try {
      localStorage.setItem('sm.tour', JSON.stringify({ status: 'dismissed', version: 99 }))
      localStorage.setItem('site-monitor-lang', 'tr')
      sessionStorage.setItem('sm.gaps.prompted', 'demo')   // giriş eksikleri penceresi tıklamayı örtmesin
      if (open != null && !sessionStorage.getItem('e2e.seeded')) {
        localStorage.setItem('sm.ih.analysisOpen', open)
        sessionStorage.setItem('e2e.seeded', '1')
      }
    } catch { /* yoksay */ }
  }, analysisOpen ?? null)
  await page.route((u) => new URL(u).pathname.startsWith('/api/'), async (route) => {
    const req = route.request()
    const url = new URL(req.url())
    const p = url.pathname
    let body = { success: true, data: [] }
    if (p === '/api/me') body = { success: true, username: 'demo', system_role: 'ADMIN', global_admin: true, team_id: 5, team_ids: [5], tour: { status: 'dismissed', version: 99 } }
    else if (p === '/api/me/permissions') body = { success: true, data: { 'incidents.view': { view: true }, 'incidents.manage': { edit: true } } }
    else if (p === '/api/admin/teams') body = { success: true, data: [{ id: 5, name: TEAM }, { id: 6, name: TEAM_B }] }
    else if (p === '/api/incidents/teams') body = { success: true, data: [{ id: 5, name: TEAM, can_manage_options: true }, { id: 6, name: TEAM_B, can_manage_options: true }] }
    else if (p === '/api/incidents') {
      listQueries.push(Object.fromEntries(url.searchParams))
      body = { success: true, data: [ROW], total: 1, page: 0, size: 20 }
    } else if (p === '/api/incidents/trends') {
      const view = url.searchParams.get('view')
      const since = url.searchParams.get('since') || ''
      if (view === 'daily' && since && since < '2026-06') {
        monthlyCalls++
        body = { success: true, data: { daily: MONTHLY_DAILY, daily_only: true, filtered: false } }
      } else if (view === 'daily') {
        body = { success: true, data: { daily: DAILY, daily_only: true, filtered: false } }
      } else {
        body = { success: true, data: { summary: { total: 1, open: 0, resolved: 1, last7: 0, last30: 1 }, by_severity: { HIGH: 1 }, by_status: { RESOLVED: 1 }, daily: DAILY, ext_filters: true,
          by_team: [{ team_id: 5, team_name: TEAM, count: 1 }], by_channel: [], by_category: [{ category: 'APPLICATION', count: 1 }] } }
      }
    } else if (p === '/api/incidents/actions/open-series') {
      seriesQueries.push(Object.fromEntries(url.searchParams))
      body = { success: true, data: openSeries(Number(url.searchParams.get('months')) || 6) }
    } else if (p === '/api/incidents/actions') body = { success: true, data: [], total: 0, page: 0, size: 25 }
    await route.fulfill({ status: 200, contentType: 'application/json', body: JSON.stringify(body) })
  })
}

/** Görünür etkileşimli öğelerden 40 px'in altında kalanlar (dokunmatik): yükseklik / genişlik ya da ::after vuruş alanı. */
function smallTargets(root) {
  const out = []
  for (const b of root.querySelectorAll('button, select, input, a[href], [role="button"]')) {
    const r = b.getBoundingClientRect()
    if (r.width === 0 || r.height === 0 || b.disabled) continue
    if (b.closest('.sr-only')) continue
    let h = r.height
    let w = r.width
    const after = getComputedStyle(b, '::after')
    if (after.position === 'absolute' && after.height && after.height !== 'auto') {
      h = Math.max(h, parseFloat(after.height) || 0)
      w = Math.max(w, parseFloat(after.width) || 0)
    }
    if (h < 39.5 || (b.getAttribute('role') === 'button' && w < 39.5)) {
      out.push(`"${(b.getAttribute('aria-label') || b.textContent || '').trim().slice(0, 40)}" ${Math.round(w)}x${Math.round(h)}`)
    }
  }
  return out
}

/** Kırpılan / taşan metin (tek düğümlü yaprak öğeler); görünmez öğeler (≤ 2 px) ve sr-only sayılmaz. */
function clipped(root) {
  return [...root.querySelectorAll('span, p, label, button, div, td, th, li, h3, h4')]
    .filter((n) => { const r = n.getBoundingClientRect(); return r.width > 2 && r.height > 2 && !n.closest('.sr-only') })
    .filter((n) => n.childElementCount === 0 && n.textContent.trim().length > 3
      && (n.scrollWidth > n.clientWidth + 1 || getComputedStyle(n).textOverflow === 'ellipsis'
        || getComputedStyle(n).webkitLineClamp !== 'none'))
    .map((n) => n.textContent.slice(0, 40))
}

/** Öğenin içinden sağa taşan alt öğeler. */
function overflow(el) {
  const lim = el.getBoundingClientRect().right + 1
  if (el.scrollWidth <= el.clientWidth + 1) return []
  return [...el.querySelectorAll('*')].filter((n) => n.getBoundingClientRect().right > lim && !n.closest('.sr-only'))
    .map((n) => `${n.tagName}.${(n.getAttribute('data-slot') || n.className || '').toString().slice(0, 60)} ${Math.round(n.getBoundingClientRect().right)}>${Math.round(lim)}`).slice(0, 8)
}

const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'laptop', width: 1280, height: 800, touch: false },
]

for (const vp of VIEWPORTS) {
  test.describe(`Olay geçmişi görünürlük — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul' })

    /** Bölgenin yerleşimi: taşma yok, kırpılma yok, dokunmatikte ≥ 40 px, ekran içinde; sayfa yatay kaymaz. */
    async function checkLayout(page, loc, label) {
      await expect(loc, label).toBeVisible()
      expect(await loc.evaluate(overflow), label).toEqual([])
      expect(await loc.evaluate(clipped), label).toEqual([])
      if (vp.touch) expect(await loc.evaluate(smallTargets), label).toEqual([])
      const b = await loc.boundingBox()
      expect(b.x, label).toBeGreaterThanOrEqual(-0.5)
      expect(b.x + b.width, label).toBeLessThanOrEqual(vp.width + 0.5)
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth + 1), label).toBe(true)
    }

    test('analiz varsayılan açık; aylık trend 12 ay, ay seçici listeyi süzer, çip temizler; seçim hatırlanır', async ({ page }) => {
      test.setTimeout(120_000)
      await page.clock.setFixedTime(NOW)
      await mock(page)
      await page.goto('/?tab=incident-history')
      await expect(page.getByText(ROW.title).first()).toBeVisible()

      // 1) Bölüm varsayılan açık, döküm kendi kartında
      const toggle = page.locator('[data-slot="stats-toggle"]').first()
      await expect(toggle).toHaveAttribute('aria-expanded', 'true')
      const bd = page.locator('[data-slot="ih-breakdown-card"]')
      await expect(bd.getByRole('heading', { level: 3 })).toBeVisible()
      await checkLayout(page, bd, 'döküm kartı')

      // 2) Aylık kip: 12 ay, tek istek, seçim hatırlanır
      const trend = page.locator('[data-slot="ih-trend-mode"]')
      await trend.getByRole('button', { name: 'Aylık' }).click()
      const chart = page.locator('[data-slot="ih-monthly-chart"]')
      await expect(chart).toBeVisible()
      expect(monthlyCalls).toBe(1)
      expect(await page.evaluate(() => localStorage.getItem('sm.ih.trendMode'))).toBe('monthly')
      await expect(page.locator('[data-slot="ih-monthly-table"] tbody tr')).toHaveCount(12)
      await expect(page.locator('[data-slot="ih-monthly-summary"]')).toContainText('11')
      const trendCard = page.locator('[data-slot="incident-trend"]')
      await expect(trendCard).toHaveAttribute('data-mode', 'monthly')
      await checkLayout(page, trendCard, 'aylık trend kartı')

      // 3) Ay seçici → liste o ayın aralığıyla istenir; çip görünür ve temizler
      const pick = page.locator('select[data-slot="ih-month-pick"]')
      const before = listQueries.length
      await pick.selectOption('2026-11')
      const chip = page.locator('[data-slot="ih-month-selected"]')
      await expect(chip).toBeVisible()
      // ay İstanbul günleriyle istenir (tarayıcı saat diliminden bağımsız — inceleme 2026-12-24)
      await expect.poll(() => listQueries.slice(before).some((q) => q.since === '2026-10-31T21:00:00' && q.until === '2026-11-30T20:59:59')).toBe(true)
      await expect.poll(() => new URL(page.url()).searchParams.get('ih_from')).toBe('2026-11-01')
      await checkLayout(page, trendCard, 'seçili ay')
      await chip.getByRole('button', { name: 'Ay süzgecini kaldır' }).click()
      await expect(chip).toHaveCount(0)
      await expect.poll(() => new URL(page.url()).searchParams.get('ih_from')).toBe(null)

      // 4) Bölüm kapatılır → hatırlanır (yeniden yüklemede kapalı, aylık kip yine aylık)
      await toggle.click()
      await expect(toggle).toHaveAttribute('aria-expanded', 'false')
      expect(await page.evaluate(() => localStorage.getItem('sm.ih.analysisOpen'))).toBe('0')
      await page.reload()
      await expect(page.getByText(ROW.title).first()).toBeVisible()
      await expect(page.locator('[data-slot="stats-toggle"]').first()).toHaveAttribute('aria-expanded', 'false')
      await page.locator('[data-slot="stats-toggle"]').first().click()
      await expect(page.locator('[data-slot="ih-monthly-chart"]')).toBeVisible()
    })

    test('olay formunda her alanın yardım simgesi açılır, ≥ 40 px, kırpılmaz', async ({ page }) => {
      test.setTimeout(120_000)
      await page.clock.setFixedTime(NOW)
      await mock(page, { analysisOpen: '0' })
      await page.goto('/?tab=incident-history')
      await expect(page.getByText(ROW.title).first()).toBeVisible()
      await page.locator('button[data-action="new"]').first().click()
      const dlg = page.getByRole('dialog').first()
      await expect(dlg).toBeVisible()
      const helps = dlg.locator('[role="button"][aria-label^="Yardım: "]')
      expect(await helps.evaluateAll((els) => els.filter((e) => e.getBoundingClientRect().width > 0).length)).toBeGreaterThanOrEqual(4)
      // Hiçbir simge <label> içinde değil (kontrolün erişilebilir adı bozulmasın)
      expect(await helps.evaluateAll((els) => els.filter((e) => e.closest('label')).length)).toBe(0)
      // Başlık alanının yardımı
      const titleHelp = dlg.getByRole('button', { name: /^Yardım: Başlık/ })
      await expect(titleHelp).toBeVisible()
      if (vp.touch) expect(await dlg.evaluate(smallTargets)).toEqual([])
      await titleHelp.click()
      const tip = page.locator('[data-slot="popover-content"]').last()
      await expect(tip).toBeVisible()
      expect((await tip.textContent()).trim().length).toBeGreaterThan(25)
      const tb = await tip.boundingBox()
      expect(tb.x).toBeGreaterThanOrEqual(-0.5)
      expect(tb.x + tb.width).toBeLessThanOrEqual(vp.width + 0.5)
      expect(await tip.evaluate(clipped)).toEqual([])
      await page.keyboard.press('Escape')
      await expect(tip).toBeHidden()
      expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth + 1)).toBe(true)
    })

    test('açık aksiyon analizi: giriş kutucuğu → aksiyonlar görünümü; uzun müdürlük / takım adları sarar', async ({ page }) => {
      test.setTimeout(120_000)
      await page.clock.setFixedTime(NOW)
      await mock(page, { analysisOpen: '0' })
      await page.goto('/?tab=incident-history')
      await expect(page.getByText(ROW.title).first()).toBeVisible()

      const tile = page.locator('[data-slot="oa-tile"]')
      await expect(tile).toHaveAttribute('data-state', 'ok')
      await expect(page.locator('[data-slot="oa-tile-line"]')).toContainText('Açık:')
      await checkLayout(page, tile, 'giriş kutucuğu')
      await page.locator('[data-slot="oa-tile-go"]').click()
      await expect.poll(() => new URL(page.url()).searchParams.get('ih_view')).toBe('actions')

      const oa = page.locator('[data-slot="oa-analysis"]')
      await expect(oa).toHaveAttribute('data-state', 'ok')
      await expect(page.locator('[data-slot="oa-kpi"]')).toHaveCount(4)
      await expect(oa.getByText(LONG_DIR).first()).toBeVisible()
      await expect(oa.getByText('Müdürlüğü belirsiz').first()).toBeVisible()
      const list = page.locator('[data-slot="oa-over-list"]')
      await expect(list).toHaveAttribute('data-layout', vp.width >= 1280 ? 'table' : 'cards')
      await expect(list.getByText(TEAM).first()).toBeVisible()
      await checkLayout(page, oa, 'açık aksiyon analizi')

      // Süzgeç: eşik 90 gün → istek + adres
      await oa.getByRole('button', { name: '90 gün', exact: true }).click()
      await expect.poll(() => seriesQueries.some((q) => q.days_over === '90')).toBe(true)
      await expect.poll(() => new URL(page.url()).searchParams.get('ih_oad')).toBe('90')
      await expect(oa).toHaveAttribute('data-state', 'ok')
      await checkLayout(page, oa, 'süzgeç sonrası')
    })
  })
}
