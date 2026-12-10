// Nöbet Rutinleri — tarih kartındaki ilerleme özeti + "Sorunlar ve notlar" paneli (2026-12-10) — gerçek tarayıcıda 390 (dokunmatik)
// / 768 (dokunmatik) / 1280. Rutin uçları durumlu sahte sunucuyla (`support/oncallRoutineMocks.js`).
//  1) Tarih kartının üstünde "N / M done" + yüzde + ince çubuk; sayı sağ raydaki ilerleme kartıyla AYNI; tik anında artar.
//  2) "Problems and notes" düğmesi panel açar: ekrana sığar, kırpma / taşma yok, hedefler ≥ 40 px; gün notu, açık sorun;
//     "Last 7 days" yedi gün grubu (hafta sonu "Not a workday"); arama süzer; "Go to the problem card" paneli kapatır ve
//     odağı kartın üstüne taşır; Esc kapatır, odak düğmeye döner.
// Tam sayfa görüntüsü EN SONDA.
import { test, expect } from '@playwright/test'
import { EN } from '../src/i18n/en.js'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, checkLayout, expectInViewport, settle } from './support/layoutAudit.js'
import { mockOncallRoutines, OR_TEAM_ID, OR_NOW } from './support/oncallRoutineMocks.js'

const PAGE = '[data-slot="or-page"]'

function tx(key, ...args) {
  const s = EN[key]
  if (typeof s !== 'string') throw new Error(`EN key missing: ${key}`)
  return args.reduce((acc, a, i) => acc.split(`{${i}}`).join(String(a)), s)
}

async function openRoutines(page, search = '') {
  await page.clock.setFixedTime(new Date(OR_NOW))
  await page.addInitScript(() => {
    try {
      localStorage.setItem('site-monitor-lang', 'en')
      sessionStorage.setItem('sm.gaps.prompted', 'demo')
    } catch { /* yoksay */ }
  })
  await mockApi(page)
  const st = await mockOncallRoutines(page)
  await page.goto(`/?tab=oncallroutines${search}`)
  await expect(page.locator(`${PAGE}[data-team="${OR_TEAM_ID}"]`)).toBeVisible({ timeout: 30_000 })
  return st
}

for (const vp of VIEWPORTS) {
  test.describe(`Nöbet rutinleri ilerleme özeti + sorunlar ve notlar — ${vp.name} (${vp.width})`, () => {
    test.use({
      viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul',
    })

    test('tarih kartı ilerlemesi, panel, son 7 gün, arama, karta git', async ({ page }) => {
      test.setTimeout(150_000)
      await openRoutines(page)

      // 1) Tarih kartının üstünde ilerleme özeti = sağ ray kartı
      const card = page.locator('[data-slot="or-date-card"]')
      const top = card.locator('[data-slot="or-date-progress"]')
      await expect(top).toBeVisible()
      const rail = page.locator('[data-slot="or-progress-text"]')
      const before = await page.locator('[data-slot="or-date-progress-text"]').innerText()
      await expect(rail).toHaveText(before)
      expect(before).toBe(tx('or.prog.text', ...before.match(/\d+/g)))
      await expect(top.locator('[data-slot="progress"]')).toBeVisible()
      await checkLayout(page, `date progress ${vp.name}`, '[data-slot="or-date-card"]')

      // Tik → özet anında artar (iyimser), ray kartıyla aynı kalır
      const firstOpen = page.locator('[data-slot="or-task"][data-required="true"][data-state="PENDING"] [data-slot="or-task-check"]').first()
      await firstOpen.click()
      await expect(page.locator('[data-slot="or-date-progress-text"]')).not.toHaveText(before)
      const after = await page.locator('[data-slot="or-date-progress-text"]').innerText()
      await expect(rail).toHaveText(after)

      // 2) Panel
      const btn = card.locator('[data-slot="or-notes-open"]')
      await expect(btn).toContainText(tx('or.notes.open'))
      await btn.click()
      const sheet = page.locator('[data-slot="or-notes-sheet"]')
      await expect(sheet).toBeVisible()
      await expect(page.locator('[data-slot="or-notes-body"]')).toHaveAttribute('data-phase', 'ok')
      await settle(page)
      await expectInViewport(sheet, vp, 'notes sheet')
      await expect(page.locator('[data-slot="or-notes-problem"][data-id="901"]')).toBeVisible()
      await checkLayout(page, `notes sheet day ${vp.name}`, '[data-slot="or-notes-sheet"]')

      // Son 7 gün: yedi gün grubu, hafta sonu nedenli
      await sheet.getByRole('button', { name: tx('or.notes.rangeWeek', 7) }).click()
      await expect(page.locator('[data-slot="or-notes-day"]')).toHaveCount(7)
      await expect(page.locator('[data-slot="or-notes-day"][data-date="2026-11-22"] [data-slot="or-notes-offday"]')).toHaveText(tx('or.notes.notWorkday'))
      await checkLayout(page, `notes sheet week ${vp.name}`, '[data-slot="or-notes-sheet"]')

      // Arama: "502" yalnız sorunu bırakır; eşleşme yoksa açıklama
      await page.locator('[data-slot="or-notes-search"]').fill('502')
      await expect(page.locator('[data-slot="or-notes-problem"]')).not.toHaveCount(0)
      await expect(page.locator('[data-slot="or-notes-day-note"]')).toHaveCount(0)
      await page.locator('[data-slot="or-notes-search"]').fill('zzzz-yok')
      await expect(page.locator('[data-slot="or-notes-empty"]')).toHaveText(tx('or.notes.noMatch'))
      await page.locator('[data-slot="or-notes-search"]').fill('')

      // Esc kapatır, odak düğmeye döner
      await page.keyboard.press('Escape')
      await expect(sheet).toHaveCount(0)
      await expect(btn).toBeFocused()

      // Karta git: panel kapanır, odak sorun kartında
      await btn.click()
      await expect(page.locator('[data-slot="or-notes-body"]')).toHaveAttribute('data-phase', 'ok')
      await page.locator('[data-slot="or-notes-problem"][data-id="901"] [data-slot="or-notes-go"]').first().click()
      await expect(sheet).toHaveCount(0)
      await expect(page.locator('[data-slot="or-problem"][data-id="901"]').first()).toBeFocused()
      await checkLayout(page, `after go ${vp.name}`, PAGE)

      await page.screenshot({ path: test.info().outputPath(`or-notes-${vp.name}.png`), fullPage: true })
    })
  })
}
