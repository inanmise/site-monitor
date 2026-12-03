// Nöbet Rutinleri — tarih başlığı, resmî tatil açıklaması ve aylık takvim (2026-12-03) — gerçek tarayıcıda 390 (dokunmatik) /
// 768 (dokunmatik) / 1280. Rutin uçları durumlu sahte sunucuyla (`support/oncallRoutineMocks.js`).
//  1) Bugün: büyük tarih ("26 November 2026", Thursday), "Today" çipi, ay yaprağı, sonraki gün kapalı; hafta şeridi okunur
//     aralık; önceki gün okuyla bir gün geri.
//  2) Takvim düğmesi → aylık takvim penceresi (ekrana sığar, gün hücreleri ≥ 40 px): durum noktaları, bugün / seçili gün,
//     gelecek gün kapalı; güne tıklamak o günü açar (URL `or_day`), pencere kapanır.
//  3) Klavye: PageUp önceki ay (Ekim) — 29 Ekim resmî tatil bayraklı, ayın tatil listesi adıyla; güne geçiş → tatil açıklaması
//     (ad + neden + görev kayma kuralı), başlık çipi, ilerleme "—", "önceki iş gününe git".
//  4) Hafta sonu: "Sunday: not a team working day", çip "Weekend".
//  5) (dizüstü) `m` kısayolu takvimi açar, Esc kapatır.
// Her adımda sayfa yatay kaymaz, metin kırpılmaz, dokunmatikte hedefler ≥ 40 px. Tam sayfa görüntüsü EN SONDA.
import { test, expect } from '@playwright/test'
import { EN } from '../src/i18n/en.js'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, checkLayout, expectInViewport } from './support/layoutAudit.js'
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

const header = (page) => page.locator('[data-slot="or-date-header"]')
const calDay = (page, d) => page.locator(`[data-slot="or-cal-day"][data-date="${d}"]`)

for (const vp of VIEWPORTS) {
  test.describe(`Nöbet rutinleri tarih + takvim — ${vp.name} (${vp.width})`, () => {
    test.use({
      viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul',
    })

    test('tarih başlığı, aylık takvim, resmî tatil ve hafta sonu açıklaması', async ({ page }) => {
      test.setTimeout(150_000)
      const st = await openRoutines(page)

      // 1) Bugün
      const head = header(page)
      await expect(head).toHaveAttribute('data-date', '2026-11-26')
      await expect(head).toHaveAttribute('data-kind', 'WORKDAY')
      await expect(page.locator('[data-slot="or-date-title"]')).toContainText('26 November 2026')
      await expect(page.locator('[data-slot="or-date-title"]')).toContainText(tx('or.weekday.4'))
      await expect(page.locator('[data-slot="or-date-relative"]')).toHaveText(tx('or.date.today'))
      await expect(page.locator('[data-slot="or-date-tile"]')).toContainText('NOV')
      await expect(page.locator('[data-slot="or-day-next"]')).toBeDisabled()
      await expect(page.locator('[data-slot="or-week-strip-range"]')).toHaveText(tx('or.week.rangeLabel', '23–29 November 2026'))
      // Başlık okunaklı: tarih metni en az 18 px
      const fs = await page.locator('[data-slot="or-date-title"] span').first().evaluate((el) => parseFloat(getComputedStyle(el).fontSize))
      expect(fs).toBeGreaterThanOrEqual(18)
      await checkLayout(page, `date header ${vp.name}`, '[data-slot="or-date-card"]')

      await page.locator('[data-slot="or-day-prev"]').click()
      await expect(page).toHaveURL(/or_day=2026-11-25/)
      await expect(head).toHaveAttribute('data-date', '2026-11-25')
      await expect(page.locator('[data-slot="or-date-relative"]')).toHaveText(tx('or.date.yesterday'))

      // 2) Takvim: aç, sığar, gün hücreleri, tıkla → gün
      await page.locator('[data-slot="or-cal-open"]').click()
      const cal = page.locator('[data-slot="or-cal"]')
      await expect(cal).toHaveAttribute('data-state', 'ok')
      await expect(cal).toHaveAttribute('data-month', '2026-11')
      await expectInViewport(cal, vp, 'calendar')
      await expect(calDay(page, '2026-11-25')).toHaveAttribute('data-status', 'INCOMPLETE')
      await expect(calDay(page, '2026-11-25')).toHaveAttribute('data-selected', 'true')
      await expect(calDay(page, '2026-11-26')).toHaveAttribute('data-today', 'true')
      await expect(calDay(page, '2026-11-27')).toHaveAttribute('aria-disabled', 'true')
      await expect(calDay(page, '2026-11-22')).toHaveAttribute('data-kind', 'WEEKEND')
      await expect(page.locator('[data-slot="or-cal-next"]')).toBeDisabled()
      await checkLayout(page, `calendar ${vp.name}`, '[data-slot="or-cal"]')
      // Gelecek gün açılmaz
      await calDay(page, '2026-11-27').click({ force: true })
      await expect(cal).toBeVisible()
      await calDay(page, '2026-11-20').click()
      await expect(cal).toHaveCount(0)
      await expect(page).toHaveURL(/or_day=2026-11-20/)
      await expect(head).toHaveAttribute('data-date', '2026-11-20')
      await expect(page.locator('[data-slot="or-date-relative"]')).toHaveText(tx('or.date.daysAgo', 6))

      // 3) Klavye: PageUp → Ekim; 29 Ekim resmî tatil
      await page.locator('[data-slot="or-cal-open"]').click()
      await expect(cal).toHaveAttribute('data-state', 'ok')
      await expect(calDay(page, '2026-11-20')).toBeFocused()
      await page.keyboard.press('PageUp')
      await expect(cal).toHaveAttribute('data-month', '2026-10')
      await expect(cal).toHaveAttribute('data-state', 'ok')
      await expect(calDay(page, '2026-10-20')).toBeFocused()
      const hol = calDay(page, '2026-10-29')
      await expect(hol).toHaveAttribute('data-kind', 'HOLIDAY')
      await expect(hol.locator('[data-slot="or-cal-day-flag"]')).toBeVisible()
      await expect(page.locator('[data-slot="or-cal-holiday"][data-date="2026-10-29"]')).toContainText('Cumhuriyet Bayramı')
      await checkLayout(page, `calendar october ${vp.name}`, '[data-slot="or-cal"]')
      await hol.click()
      await expect(page).toHaveURL(/or_day=2026-10-29/)
      await expect(head).toHaveAttribute('data-kind', 'HOLIDAY')
      await expect(page.locator('[data-slot="or-date-kind"]')).toHaveText(tx('or.date.holiday', 'Cumhuriyet Bayramı'))
      await expect(page.locator('[data-slot="or-date-tile"]')).toContainText('OCT')
      const block = page.locator('[data-slot="or-not-workday"]')
      await expect(block).toHaveAttribute('data-kind', 'HOLIDAY')
      await expect(block).toContainText(tx('or.day.holiday', 'Cumhuriyet Bayramı'))
      await expect(block).toContainText(tx('or.day.holidayBody', '29 October 2026'))
      await expect(block).toContainText(tx('or.day.notWorkdayHint'))
      await expect(page.locator('[data-slot="or-progress-text"]')).toHaveText(tx('or.prog.holiday'))
      await expect(page.locator('[data-slot="or-progress"]')).not.toContainText('0/0')
      await expect(page.locator('[data-slot="or-bottom-bar"]')).toHaveCount(0)
      await checkLayout(page, `holiday day ${vp.name}`, PAGE)
      await page.locator('[data-slot="or-not-workday-prev"]').click()
      await expect(page).toHaveURL(/or_day=2026-10-28/)
      await expect(head).toHaveAttribute('data-kind', 'WORKDAY')

      // 4) Hafta sonu
      await page.goto(`/?tab=oncallroutines&or_day=2026-11-22`)
      await expect(header(page)).toHaveAttribute('data-kind', 'WEEKEND', { timeout: 30_000 })
      await expect(page.locator('[data-slot="or-date-kind"]')).toHaveText(tx('or.date.weekend'))
      await expect(page.locator('[data-slot="or-not-workday"]')).toContainText(tx('or.day.weekendTitle', tx('or.weekday.7')))
      await checkLayout(page, `weekend day ${vp.name}`, PAGE)

      // 5) Dizüstü: m kısayolu takvimi açar, Esc kapatır
      if (!vp.touch) {
        await page.locator('[data-slot="or-date-title"]').click()
        await page.keyboard.press('m')
        await expect(page.locator('[data-slot="or-cal"]')).toHaveAttribute('data-state', 'ok')
        await page.keyboard.press('Escape')
        await expect(page.locator('[data-slot="or-cal"]')).toHaveCount(0)
      }

      expect(st.unknown, 'mock: unrecognised on-call routine endpoints').toEqual([])
      await page.screenshot({ path: test.info().outputPath(`or-dates-${vp.name}.png`), fullPage: true })
    })
  })
}
