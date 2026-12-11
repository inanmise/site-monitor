// Nöbet Rutinleri — sorun yönetimi (paket B, 2026-12-11) — gerçek tarayıcıda 390 (dokunmatik) / 768 (dokunmatik) / 1280.
// Rutin uçları durumlu sahte sunucuyla (`support/oncallRoutineMocks.js`); paket B alanları kancayla eklenir.
//  1) Açık sorun kartında çözüm süresi rozeti (süresi doldu, ikinci eşik geçti), tekrarlayan sorun notu ve izleme bağı
//     düğmesi; kırpma / taşma yok, hedefler ≥ 40 px.
//  2) "Link to monitor / alarm" seçici: ekrana sığar; arama sonuçları gelir; seçince PUT gövdesi doğru, kart bağı gösterir.
//  3) Gizli bağ: "you cannot see it" metni, ad / kimlik yok, gezinme yok.
//  4) Görünür bağa tıklayınca izleme sayfası açılır (`tab=ping&monitor=…`).
// Tam sayfa görüntüsü EN SONDA.
import { test, expect } from '@playwright/test'
import { EN } from '../src/i18n/en.js'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, checkLayout, expectInViewport, settle } from './support/layoutAudit.js'
import { mockOncallRoutines, OR_TEAM_ID, OR_NOW } from './support/oncallRoutineMocks.js'

const PAGE = '[data-slot="or-page"]'
const CARD = '[data-slot="or-problem"][data-id="901"]'
const LONG_MONITOR = 'Ödeme ağ geçidi — Dijital Kanallar Uygulama Destek (7/24) birincil ICMP denetimi'

function tx(key, ...args) {
  const s = EN[key]
  if (typeof s !== 'string') throw new Error(`EN key missing: ${key}`)
  return args.reduce((acc, a, i) => acc.split(`{${i}}`).join(String(a)), s)
}

async function openRoutines(page, { link = null } = {}) {
  await page.clock.setFixedTime(new Date(OR_NOW))
  await page.addInitScript(() => {
    try {
      localStorage.setItem('site-monitor-lang', 'en')
      sessionStorage.setItem('sm.gaps.prompted', 'demo')
    } catch { /* yoksay */ }
  })
  await mockApi(page)
  const st = await mockOncallRoutines(page)
  const pr = st.problems.find((x) => x.id === 901)
  // Açılış 2026-11-24 06:05Z, YÜKSEK = 4 sa → süre doldu, iki katı da geçti (escalated)
  pr.sla = { state: 'escalated', hours: 4, opened_at: '2026-11-24T06:05:00Z', due_at: '2026-11-24T10:05:00Z', escalate_at: '2026-11-24T14:05:00Z' }
  pr.recurring = { count: 4, days: 30, threshold: 3 }
  if (link) pr.link = link
  st.searches = []
  st.linkBodies = []
  st.hooks.push(async ({ method, path, query, body, ok }) => {
    let m
    if ((m = /^\/teams\/(\d+)\/link-search$/.exec(path)) && method === 'GET') {
      st.searches.push(query)
      if (query.q === 'kesik') {
        // inceleme B4: sunucu sonuçları kesti — boş liste "eşleşen yok" demez
        await ok({ items: [], truncated: true, max: 20 })
        return true
      }
      if (query.q === 'cok') {
        await ok({ items: [{ kind: 'MONITOR', type: 'ping', id: 77, name: LONG_MONITOR, target: 'gw.odeme.example.com', active: true }],
          truncated: true, max: 20 })
        return true
      }
      if (query.kind === 'alert') {
        await ok({ items: [{ kind: 'ALERT', type: null, id: 812, name: 'api.odeme.example.com', alert_type: 'HTTP_DOWN', level: 'CRITICAL', resolved: false }] })
        return true
      }
      await ok({ items: [
        { kind: 'MONITOR', type: 'ping', id: 77, name: LONG_MONITOR, target: 'gw.odeme.example.com', active: true },
        { kind: 'MONITOR', type: 'http', id: 78, name: 'Ödeme API sağlık ucu', target: 'https://api.odeme.example.com/health', active: true },
      ] })
      return true
    }
    if ((m = /^\/problems\/(\d+)\/link$/.exec(path)) && method === 'PUT') {
      st.linkBodies.push(body)
      const p = st.problems.find((x) => x.id === Number(m[1]))
      p.version = (p.version || 1) + 1
      if (body.link == null) delete p.link
      else p.link = { kind: body.link.kind, type: body.link.type ?? null, id: body.link.id, name: LONG_MONITOR, target: 'gw.odeme.example.com', active: true }
      await ok({ problem: JSON.parse(JSON.stringify(p)) })
      return true
    }
    return false
  })
  await page.goto('/?tab=oncallroutines')
  await expect(page.locator(`${PAGE}[data-team="${OR_TEAM_ID}"]`)).toBeVisible({ timeout: 30_000 })
  return st
}

for (const vp of VIEWPORTS) {
  test.describe(`Nöbet rutinleri sorun yönetimi — ${vp.name} (${vp.width})`, () => {
    test.use({
      viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul',
    })

    test('SLA rozeti, tekrarlayan not, izleme bağlama ve bağa gitme', async ({ page }) => {
      test.setTimeout(150_000)
      const st = await openRoutines(page)
      const card = page.locator(CARD).first()
      await card.scrollIntoViewIfNeeded()

      // 1) Rozet + not
      const sla = card.locator('[data-slot="or-problem-sla"]')
      await expect(sla).toHaveAttribute('data-state', 'escalated')
      await expect(sla).toHaveAttribute('data-tone', 'destructive')
      // 08:41Z − 10:05Z (iki gün önce) = 46 sa 36 dk geçti
      await expect(sla).toHaveText(tx('or.pm.slaEscalated', tx('or.pm.hours', 46)))
      await expect(card.locator('[data-slot="or-problem-recurring"]')).toContainText(tx('or.pm.recurring', 4, 30))
      await settle(page)
      await checkLayout(page, `problem card ${vp.name}`, CARD)

      // 2) Seçici
      await card.locator('[data-slot="or-problem-link-open"]').click()
      const dialog = page.locator('[data-slot="or-problem-link-dialog"]')
      await expect(dialog).toBeVisible()
      await page.locator('[data-slot="or-problem-link-search"]').fill('odeme')
      const option = page.locator('[data-slot="or-problem-link-option"][data-id="77"]')
      await expect(option).toBeVisible()
      await expect(page.locator('[data-slot="or-problem-link-option"]')).toHaveCount(2)
      expect(st.searches.at(-1)).toMatchObject({ kind: 'monitor', q: 'odeme' })
      await settle(page)
      await expectInViewport(page.getByRole('dialog'), vp, 'link dialog')
      await checkLayout(page, `link dialog ${vp.name}`, '[role="dialog"]')

      await option.click()
      await expect(dialog).toHaveCount(0)
      expect(st.linkBodies.at(-1)).toEqual({ version: 1, link: { kind: 'MONITOR', id: 77, type: 'ping' } })
      const chip = card.locator('[data-slot="or-problem-link"][data-state="visible"]')
      await expect(chip).toContainText(tx('or.pm.linkMonitor', LONG_MONITOR))
      await expect(card.locator('[data-slot="or-problem-link-open"]')).toHaveText(tx('or.pm.linkChange'))
      await checkLayout(page, `linked card ${vp.name}`, CARD)

      // 4) Bağa gitme
      await chip.click()
      await expect(page).toHaveURL(/[?&]tab=ping\b/)
      await expect(page).toHaveURL(/[?&]monitor=77\b/)

      await page.screenshot({ path: test.info().outputPath(`or-problems-${vp.name}.png`), fullPage: true })
    })

    test('kesilen arama "aramayı daraltın" der, "eşleşen yok" demez (inceleme B4)', async ({ page }) => {
      test.setTimeout(120_000)
      await openRoutines(page)
      const card = page.locator(CARD).first()
      await card.scrollIntoViewIfNeeded()
      await card.locator('[data-slot="or-problem-link-open"]').click()
      const dialog = page.locator('[data-slot="or-problem-link-dialog"]')
      await expect(dialog).toBeVisible()
      const search = page.locator('[data-slot="or-problem-link-search"]')
      await search.fill('kesik')
      const note = page.locator('[data-slot="or-problem-link-truncated"]')
      await expect(note).toBeVisible()
      await expect(note).toHaveText(tx('or.pm.truncatedEmpty'))
      await expect(page.locator('[data-slot="or-problem-link-empty"]')).toHaveCount(0)
      await search.fill('cok')
      await expect(page.locator('[data-slot="or-problem-link-option"]')).toHaveCount(1)
      await expect(note).toHaveText(tx('or.pm.truncated'))
      await settle(page)
      await expectInViewport(page.getByRole('dialog'), vp, 'truncated link dialog')
      await checkLayout(page, `truncated link dialog ${vp.name}`, '[role="dialog"]')
    })

    test('gizli bağ adı ve kimliği göstermez, gezinme yok', async ({ page }) => {
      test.setTimeout(120_000)
      await openRoutines(page, { link: { kind: 'ALERT', type: null, hidden: true } })
      const card = page.locator(CARD).first()
      await card.scrollIntoViewIfNeeded()
      const chip = card.locator('[data-slot="or-problem-link"]')
      await expect(chip).toHaveAttribute('data-state', 'hidden')
      await expect(chip).not.toContainText('812')
      expect(await chip.evaluate((el) => el.tagName)).not.toBe('BUTTON')
      await checkLayout(page, `hidden link ${vp.name}`, CARD)
    })
  })
}
