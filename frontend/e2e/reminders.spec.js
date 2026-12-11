// Hatırlatmalar (2026-12-11) — gerçek tarayıcıda 390 (dokunmatik) / 768 (dokunmatik) / 1280:
//  1) Sayfa: kart ızgarası, sayım kartları (Bugün / Zamanlanmış / Tümü / Acil / Tamamlanmış), liste kenarı; "Acil" kartı
//     yalnız bayraklı kartları bırakır; uzun AD adları ve başlıklar kırpılmaz, sayfa yatay kaymaz, hedefler ≥ 40 px.
//  2) Yeni hatırlatma: başlık + "Yarın sabah" hazır zamanı + satır içi yeni liste (renk seçimi) + alt görev; kayıt gövdesi
//     sunucuya doğru gider; pencere ekrana sığar.
//  3) Var olan kaydı açma: alt görevler + görseller okunur; "Görsel yükle" ile PNG yüklenir, listeye eklenir.
//  4) Tamamlama: not yazılır, `version` ile gider; yinelenen kayıt ileri alınır.
//  5) Eski sunucu (404) "bu sürümde yok" der — asla "hatırlatma yok".
// Tam sayfa görüntüsü EN SONDA alınır (fullPage görüntüsü Chromium'un dokunmatik öykünmesini sıfırlar).
import { test, expect } from '@playwright/test'
import { EN } from '../src/i18n/en.js'
import { mockApi, PREFS } from './support/monitorMocks.js'
import { VIEWPORTS, checkLayout, expectInViewport } from './support/layoutAudit.js'
import { mockReminders, reminderState, RM_NOW, RM_TEAM_NAME } from './support/reminderMocks.js'
import { orPng } from './support/oncallRoutineMocks.js'

const PAGE = '[data-slot="rm-page"]'
const DIALOG = '[role="dialog"]'

function tx(key, ...args) {
  const s = EN[key]
  if (typeof s !== 'string') throw new Error(`EN key missing: ${key}`)
  return args.reduce((acc, a, i) => acc.split(`{${i}}`).join(String(a)), s)
}

async function boot(page, { url = '/?tab=reminders', unsupported = false } = {}) {
  await page.clock.setFixedTime(new Date(RM_NOW))
  await page.addInitScript(() => {
    try {
      localStorage.setItem('site-monitor-lang', 'en')
      sessionStorage.setItem('sm.gaps.prompted', 'admin')
    } catch { /* depolama yok */ }
  })
  await mockApi(page, { prefs: PREFS })
  const st = reminderState()
  await mockReminders(page, { state: st, unsupported })   // SONRA bağlanır → /api/reminders buradan
  await page.goto(url)
  return st
}

async function finish(page, name) {
  await page.screenshot({ path: test.info().outputPath(`${name}.png`), fullPage: true })
}

for (const vp of VIEWPORTS) {
  test.describe(`Hatırlatmalar — ${vp.name} (${vp.width})`, () => {
    test.use({
      viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul',
    })

    test('kartlar, sayım kartları ve "Acil" süzgeci sığar', async ({ page }) => {
      test.setTimeout(120_000)
      await boot(page)
      await expect(page.locator(`${PAGE}[data-state="ok"]`)).toBeVisible({ timeout: 30_000 })
      // Tamamlanmış kart varsayılan "Tümü" görünümünde yok (5 etkin)
      await expect(page.locator('[data-slot="rm-card"]')).toHaveCount(5)
      await expect(page.locator('[data-slot="rm-card"][data-state="overdue"]')).toHaveCount(1)
      await expect(page.locator('[data-slot="rm-card-owner"]').first()).toContainText(RM_TEAM_NAME)
      await checkLayout(page, `${vp.name} page`, PAGE)

      await page.locator('[data-slot="stat-item"][data-key="flagged"]').click()
      await expect(page.locator('[data-slot="rm-card"]')).toHaveCount(2)
      await expect(page.locator('[data-slot="rm-card"]:not([data-flagged="true"])')).toHaveCount(0)
      await expect(page).toHaveURL(/[?&]rm_cat=flagged/)

      await page.locator('[data-slot="stat-item"][data-key="done"]').click()
      await expect(page.locator('[data-slot="rm-card"]')).toHaveCount(1)
      await expect(page.locator('[data-slot="rm-card"][data-state="done"]')).toHaveCount(1)
      await checkLayout(page, `${vp.name} done`, PAGE)
      await finish(page, `reminders-page-${vp.name}`)
    })

    test('yeni hatırlatma: hazır zaman, yeni liste + renk, alt görev', async ({ page }) => {
      test.setTimeout(120_000)
      const st = await boot(page)
      await expect(page.locator(`${PAGE}[data-state="ok"]`)).toBeVisible({ timeout: 30_000 })
      await page.locator('[data-slot="rm-new"]').click()
      const dlg = page.locator(DIALOG).last()
      await expect(dlg.locator('[data-slot="rm-f-title"]')).toBeVisible()
      await dlg.locator('[data-slot="rm-f-title"]').fill('Domain kaydı yenileme — kurumsal alan adları')
      await dlg.locator('[data-slot="rm-f-list"]').selectOption('new')
      await dlg.locator('[data-slot="rm-f-newlist-name"]').fill('Alan adları')
      await dlg.locator('[data-slot="rm-color"][data-color="teal"]').click()
      await dlg.locator('[data-slot="smart-datetime-preset"][data-preset="tomorrowMorning"]').click()
      await expect(dlg.locator('[data-slot="smart-datetime-context"]')).toBeVisible()
      await dlg.locator('[data-slot="rm-f-subtask-new"]').fill('Kayıt firmasından fatura iste')
      await dlg.locator('[data-slot="rm-f-subtask-add"]').click()
      await expect(dlg.locator('[data-slot="rm-f-subtask"]')).toHaveCount(1)
      await checkLayout(page, `${vp.name} dialog`, DIALOG)
      await expectInViewport(dlg, vp, `${vp.name} dialog`)

      await dlg.locator('[data-slot="rm-dlg-save"]').click()
      await expect.poll(() => st.requests.filter((r) => r.method === 'POST' && r.path === '/api/reminders').length).toBe(1)
      const body = st.requests.find((r) => r.method === 'POST' && r.path === '/api/reminders').body
      expect(body.title).toBe('Domain kaydı yenileme — kurumsal alan adları')
      expect(body.new_list).toEqual({ name: 'Alan adları', color: 'teal' })
      expect(body.subtasks).toEqual([{ title: 'Kayıt firmasından fatura iste', done: false }])
      // Yarın sabah 09:00 İstanbul = 06:00 UTC
      const dueText = JSON.stringify({ due_at: body.due_at, due_date: body.due_date, due_time: body.due_time })
      expect(dueText).toMatch(/2026-12-12/)
      await expect(page.locator(DIALOG)).toHaveCount(0)
      await finish(page, `reminders-new-${vp.name}`)
    })

    test('kaydı açma: alt görevler, görseller ve görsel yükleme', async ({ page }) => {
      test.setTimeout(120_000)
      const st = await boot(page)
      await expect(page.locator(`${PAGE}[data-state="ok"]`)).toBeVisible({ timeout: 30_000 })
      const card = page.locator('[data-slot="rm-card"][data-state="overdue"]')
      await expect(card.locator('[data-slot="rm-card-subtasks"]')).toBeVisible()
      await card.locator('[data-slot="rm-card-open"]').click()
      const dlg = page.locator(DIALOG).last()
      await expect(dlg.locator('[data-slot="rm-f-subtask"]')).toHaveCount(5)
      await expect(dlg.locator('[data-slot="rm-image"]')).toHaveCount(2)
      await dlg.locator('[data-slot="rm-image-input"]').setInputFiles({ name: 'ekran.png', mimeType: 'image/png', buffer: orPng(64, 48) })
      await expect(dlg.locator('[data-slot="rm-image"]')).toHaveCount(3, { timeout: 20_000 })
      expect(st.requests.some((r) => r.method === 'POST' && /\/api\/reminders\/101\/images$/.test(r.path))).toBe(true)
      await checkLayout(page, `${vp.name} detail`, DIALOG)
      await finish(page, `reminders-detail-${vp.name}`)
    })

    test('tamamlama notlu gider, yinelenen kayıt ileri alınır', async ({ page }) => {
      test.setTimeout(120_000)
      const st = await boot(page)
      await expect(page.locator(`${PAGE}[data-state="ok"]`)).toBeVisible({ timeout: 30_000 })
      const card = page.locator('[data-slot="rm-card"][data-state="overdue"]')
      await card.locator('[data-slot="rm-card-complete"]').click()
      await expect(page.locator('[data-slot="rm-complete-dialog"]')).toBeVisible()
      await page.locator('[data-slot="rm-complete-note"]').fill('Sözleşme imzalandı, arşive yüklendi.')
      await checkLayout(page, `${vp.name} complete`, DIALOG)
      await page.locator('[data-slot="rm-complete-confirm"]').click()
      await expect.poll(() => st.requests.filter((r) => /\/api\/reminders\/101\/complete$/.test(r.path)).length).toBe(1)
      const body = st.requests.find((r) => /\/api\/reminders\/101\/complete$/.test(r.path)).body
      expect(body).toEqual({ note: 'Sözleşme imzalandı, arşive yüklendi.', version: 1 })
      await expect(page.locator('[data-slot="rm-complete-dialog"]')).toHaveCount(0)
      await expect(page.locator('[data-slot="rm-card"][data-state="overdue"]')).toHaveCount(0)
    })

    test('eski sunucu "bu sürümde yok" der', async ({ page }) => {
      test.setTimeout(90_000)
      await boot(page, { unsupported: true })
      await expect(page.locator(`${PAGE}[data-state="unsupported"]`)).toBeVisible({ timeout: 30_000 })
      await expect(page.getByText(tx('rm.unsupported'))).toBeVisible()
      await expect(page.locator('[data-slot="rm-card"]')).toHaveCount(0)
      await checkLayout(page, `${vp.name} unsupported`, PAGE)
    })
  })
}
