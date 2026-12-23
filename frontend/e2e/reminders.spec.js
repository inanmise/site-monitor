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

    test('düzenleme: uzun AD adlı sorumlu kesilmez, alan dokunmatikte ≥ 40 px (2026-12-24)', async ({ page }) => {
      test.setTimeout(120_000)
      const st = await boot(page)
      const LONG_RESP = 'Mehmet Can Öztürk Yıldırım (Ödeme Sistemleri ve Kart Operasyonları / Kıdemli İş Analisti)'
      st.items.find((x) => x.id === 101).responsible_name = LONG_RESP
      await expect(page.locator(`${PAGE}[data-state="ok"]`)).toBeVisible({ timeout: 30_000 })
      await page.locator('[data-slot="rm-card"][data-state="overdue"] [data-slot="rm-card-open"]').click()
      const dlg = page.locator(DIALOG).last()
      const field = dlg.locator('[data-field="responsible_user_id"]')
      await field.scrollIntoViewIfNeeded()
      // Üye listesi okundu ve sorumlu listede yok; sunucu "takımdan ayrıldı" diyor → ad + "takımda değil"
      await expect(field).toContainText(`${LONG_RESP} (${tx('rm.resp.notMember')})`)
      const trigger = field.locator('button').first()
      const geo = await trigger.evaluate((el) => {
        const span = el.querySelector('span') || el
        const r = el.getBoundingClientRect()
        return { h: r.height, w: r.width, sw: span.scrollWidth, cw: span.clientWidth, vw: document.documentElement.clientWidth }
      })
      expect(geo.sw, 'sorumlu adı yatay kesilmez').toBeLessThanOrEqual(geo.cw + 1)
      expect(geo.w).toBeLessThanOrEqual(geo.vw)
      if (vp.touch) expect(geo.h, 'sorumlu alanı dokunmatikte ≥ 40 px').toBeGreaterThanOrEqual(40)
      await checkLayout(page, `${vp.name} responsible`, DIALOG)
      await finish(page, `reminders-responsible-${vp.name}`)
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

    test('boş durum: ilk kullanımda tam genişlik ve ortalı; listeler varken liste kutusuyla hizalı, araç çubuğu yok', async ({ page }) => {
      await page.clock.setFixedTime(new Date(RM_NOW))
      await page.addInitScript(() => {
        try { localStorage.setItem('site-monitor-lang', 'en'); sessionStorage.setItem('sm.gaps.prompted', 'admin') } catch { /* yok */ }
      })
      await mockApi(page, { prefs: PREFS })
      const st = reminderState()
      st.items.length = 0
      const keptLists = st.lists.splice(0)
      await mockReminders(page, { state: st })
      await page.goto('/?tab=reminders')
      // 1) ne hatırlatma ne liste: boş durum sayfa içeriğinin tam genişliğinde, başlığı ortada; araç çubuğu ve liste kutusu yok
      const start = page.locator(`${PAGE} [data-slot="rm-empty-start"]`)
      await expect(start).toBeVisible()
      await expect(start).toContainText(tx('rm.empty'))
      await expect(page.locator(`${PAGE} [data-slot="rm-toolbar"]`)).toHaveCount(0)
      await expect(page.locator(`${PAGE} [data-slot="rm-lists"]`)).toHaveCount(0)
      await expect(start.locator('[data-slot="rm-empty-list-new"]')).toBeVisible()
      const box = await start.boundingBox()
      const stats = await page.locator(`${PAGE} [data-slot="stat-item"]`).first().locator('xpath=ancestor::*[contains(@class,"rounded")][1]').boundingBox()
      const pageBox = await page.locator(PAGE).boundingBox()
      expect(Math.abs((box.x - pageBox.x) - ((pageBox.x + pageBox.width) - (box.x + box.width)))).toBeLessThanOrEqual(2)
      const title = await start.locator('[data-slot="empty-title"]').boundingBox()
      expect(Math.abs((title.x + title.width / 2) - (box.x + box.width / 2))).toBeLessThanOrEqual(2)
      expect(stats).not.toBeNull()
      await checkLayout(page, 'rm-empty-start', PAGE)
      // 2) liste var, hatırlatma yok: liste kutusu kalır, araç çubuğu yok, boş durum liste kutusuyla aynı satırda başlar (geniş ekran)
      st.lists.push(...keptLists)
      await page.locator(`${PAGE} [data-slot="rm-refresh"], ${PAGE} button:has-text("${tx('rm.refresh')}")`).first().click()
      const inList = page.locator(`${PAGE} [data-slot="rm-empty-lists"]`)
      await expect(inList).toBeVisible()
      await expect(page.locator(`${PAGE} [data-slot="rm-toolbar"]`)).toHaveCount(0)
      const lists = await page.locator(`${PAGE} [data-slot="rm-lists"]`).boundingBox()
      const emptyBox = await inList.boundingBox()
      if (vp.width >= 1024) expect(Math.abs(emptyBox.y - lists.y)).toBeLessThanOrEqual(2)
      await checkLayout(page, 'rm-empty-lists', PAGE)
      await finish(page, `rm-empty-${vp.name}`)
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
