// Bakım pencereleri uçtan uca (yayın öncesi kapı, 2026-11-15).
//
// Global yönetici: boş kayıtta ad / izleme / başlangıç hataları ALANLARIN ALTINDA, istek gitmez; tek seferlik pencere
// (izleme seçici → HTTP izlemesi, takvimden gün + saat, 120 dk ön ayarı) → POST gövdesi (hedef {type, target, name},
// durationMinutes 120, recurrence NONE); "Tüm izlemeler" yalnız global yöneticide → POST allMonitors:true, targets []. Liste:
// duraklat → POST /pause; sil → onay → DELETE. Kapsamlı yönetici: "Tüm izlemeler" kutusu yok, hedef seçmeden kayıt
// edilemez. Telefon (390, dokunmatik), tablet (768, dokunmatik), dizüstü (1280): taşma yok, metin kesilmez, dokunma ≥ 40 px.
import { test, expect } from '@playwright/test'
import { mockApi, MONITORS } from './support/monitorMocks.js'
import { GATE_VIEWPORTS, expectLayout, expectInViewport, json } from './support/gateChecks.js'

const ahead = (h) => new Date(Date.now() + h * 3_600_000).toISOString().slice(0, 19)
const WINDOWS = [
  { id: 1, name: 'Ödeme altyapısı gece yama penceresi (Kurumsal ve Bireysel Bankacılık Uçları)', description: 'Veritabanı yama penceresi — tüm ödeme uçları',
    all_monitors: false, targets: [{ type: 'http', target: MONITORS.http[0].url, name: MONITORS.http[0].name }], target_count: 1,
    recurrence: 'NONE', start_at: ahead(30), timezone: 'Europe/Istanbul', duration_minutes: 90, status: 'scheduled', team_id: 1,
    created_by: 'Ayşegül Nur Karaosmanoğlu-Yıldırımtekin', next_occurrence: ahead(30) },
  { id: 2, name: 'Haftalık ağ bakımı', description: null, all_monitors: true, targets: [], target_count: 0, recurrence: 'WEEKLY',
    days_of_week: '2,4', start_at: ahead(-200), timezone: 'Europe/Istanbul', duration_minutes: 60, status: 'scheduled', team_id: 1,
    created_by: 'demo', next_occurrence: ahead(40) },
]

async function mockMaintenance(page, { globalAdmin = true, windows = WINDOWS } = {}) {
  const sink = { posts: [], puts: [], paused: [], deleted: [] }
  await mockApi(page, { role: 'ADMIN', globalAdmin })
  await page.route((u) => new URL(u).pathname.startsWith('/api/monitoring/maintenance'), async (route) => {
    const req = route.request()
    const p = new URL(req.url()).pathname
    const m = req.method()
    let mt
    if (p === '/api/monitoring/maintenance' && m === 'GET') return route.fulfill(json({ success: true, data: windows }))
    if (p === '/api/monitoring/maintenance' && m === 'POST') {
      sink.posts.push(JSON.parse(req.postData() || '{}'))
      return route.fulfill(json({ success: true, data: { id: 99 } }))
    }
    if ((mt = p.match(/^\/api\/monitoring\/maintenance\/(\d+)\/pause$/)) && m === 'POST') {
      sink.paused.push(Number(mt[1]))
      return route.fulfill(json({ success: true }))
    }
    if ((mt = p.match(/^\/api\/monitoring\/maintenance\/(\d+)$/)) && m === 'PUT') {
      sink.puts.push({ id: Number(mt[1]), body: JSON.parse(req.postData() || '{}') })
      return route.fulfill(json({ success: true, data: {} }))
    }
    if ((mt = p.match(/^\/api\/monitoring\/maintenance\/(\d+)$/)) && m === 'DELETE') {
      sink.deleted.push(Number(mt[1]))
      return route.fulfill(json({ success: true }))
    }
    if (p === '/api/monitoring/maintenance/active') return route.fulfill(json({ success: true, data: [] }))
    return route.fallback()
  })
  return sink
}

async function openEditor(page) {
  await page.goto('/?tab=maintenance')
  await page.locator('[data-slot="mw-list"]').waitFor({ timeout: 60_000 })
  await page.getByRole('button', { name: 'New window', exact: true }).first().click()
  const dlg = page.getByRole('dialog', { name: 'New Maintenance Window' })
  await expect(dlg).toBeVisible()
  return dlg
}

/** Takvimden bugünden sonraki ilk seçilebilir gün + saat 22:00, "Done". */
async function pickStart(page, dlg) {
  await dlg.locator('[data-slot="date-picker-trigger"]').first().click()
  const cal = page.locator('[data-slot="calendar"]').last()
  await expect(cal).toBeVisible()
  // Sonraki aya geç: bugünün ötesinde kesin seçilebilir gün
  await cal.locator('[data-slot="calendar-nav-button"]').last().click()
  await cal.locator('button[data-day]:not([disabled])').nth(10).click()
  await page.locator('input[type="time"]').last().fill('22:00')
  await page.getByRole('button', { name: 'Done', exact: true }).last().click()
}

/** Satır eylemi: masaüstünde satırdaki simge düğmesi, telefonda "İşlemler" menüsü. */
async function rowAction(page, w, action) {
  const direct = page.getByRole('button', { name: `${w.name} — ${action}`, exact: true })
  if (await direct.isVisible().catch(() => false)) { await direct.click(); return }
  // Önceki menünün kapanış animasyonu bitmeden yeni menü açılırsa iki menü birden görünür — önce kapanmasını bekle
  await expect(page.getByRole('menu')).toHaveCount(0)
  await page.getByRole('button', { name: `${w.name} — Actions` }).click()
  await page.getByRole('menu').getByRole('menuitem', { name: action, exact: true }).click()
}

for (const vp of GATE_VIEWPORTS) {
  test.describe(`bakım pencereleri — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('global yönetici: alan hataları → hedefli tek seferlik pencere POST → "Tüm izlemeler" POST', async ({ page }) => {
      test.setTimeout(150_000)
      const sink = await mockMaintenance(page)
      let dlg = await openEditor(page)
      await expectInViewport(dlg, vp.width, 'bakım penceresi formu')

      // Boş kayıt: hatalar alanların altında, istek gitmez
      await dlg.getByRole('button', { name: 'Save', exact: true }).click()
      await expect(dlg.getByText('Please correct the highlighted fields.')).toBeVisible()
      await expect(dlg.locator('[data-slot="field"][data-invalid="true"]').filter({ hasText: 'Name is required' })).toHaveCount(1)
      await expect(dlg.locator('[data-slot="mw-targets"]')).toContainText('Select at least one monitor (or all)')
      await expect(dlg.locator('[data-slot="field"][data-invalid="true"]').filter({ hasText: 'Start time is required' })).toHaveCount(1)
      expect(sink.posts).toHaveLength(0)
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `bakım formu hatalar @${vp.name}` })

      // Hedefli tek seferlik pencere
      await dlg.getByRole('textbox', { name: /^Name/ }).fill('Ödeme API sürüm geçişi')
      await dlg.getByRole('tab', { name: /HTTP/ }).click()
      const target = MONITORS.http[2]
      await dlg.locator('[data-slot="mtp-item"]').filter({ hasText: target.name }).click()
      await expect(dlg.locator('[data-slot="mtp-item"][data-state="on"]')).toHaveCount(1)
      await pickStart(page, dlg)
      await dlg.locator('[data-slot="mw-duration-preset"]').nth(2).click()   // DURATION_PRESETS[2] = 120 dk
      await expect(dlg.locator('[data-slot="mw-summary"]')).not.toContainText('Pick a start')
      await dlg.getByRole('button', { name: 'Save', exact: true }).click()
      await expect.poll(() => sink.posts.length, { timeout: 15_000 }).toBe(1)
      expect(sink.posts[0]).toMatchObject({ name: 'Ödeme API sürüm geçişi', allMonitors: false, durationMinutes: 120, recurrence: 'NONE',
        targets: [{ type: 'http', target: target.url, name: target.name }], daysOfWeek: null, dayOfMonth: null })
      expect(sink.posts[0].startAt).toMatch(/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}$/)
      await expect(page.getByText('Maintenance window saved')).toBeVisible()
      await expect(dlg).toHaveCount(0)

      // "Tüm izlemeler" (global yönetici)
      dlg = await openEditor(page)
      await dlg.getByRole('textbox', { name: /^Name/ }).fill('Veri merkezi elektrik bakımı')
      await dlg.getByRole('checkbox', { name: 'All monitors (cover everything)' }).click()
      await expect(dlg.locator('[data-slot="mtp-item"]')).toHaveCount(0)
      await pickStart(page, dlg)
      await dlg.getByRole('button', { name: 'Save', exact: true }).click()
      await expect.poll(() => sink.posts.length, { timeout: 15_000 }).toBe(2)
      expect(sink.posts[1]).toMatchObject({ name: 'Veri merkezi elektrik bakımı', allMonitors: true, targets: [] })
    })

    test('liste: duraklat → POST /pause; sil → onay → DELETE', async ({ page }) => {
      test.setTimeout(120_000)
      const sink = await mockMaintenance(page)
      await page.goto('/?tab=maintenance')
      const list = page.locator('[data-slot="mw-list"]')
      await expect(list.locator('[data-id="1"]')).toBeVisible({ timeout: 60_000 })
      await expectLayout(page, '[data-slot="maintenance-page"]', { touch: vp.touch, label: `bakım listesi @${vp.name}` })

      await rowAction(page, WINDOWS[0], 'Pause')
      await expect.poll(() => sink.paused).toEqual([1])

      await rowAction(page, WINDOWS[1], 'Delete')
      const confirm = page.getByRole('dialog', { name: 'Delete' })
      await expect(confirm).toBeVisible()
      await expect(confirm).toContainText('Delete this maintenance window?')
      await expectInViewport(confirm, vp.width, 'silme onayı')
      expect(sink.deleted).toHaveLength(0)
      await confirm.getByRole('button', { name: 'Delete', exact: true }).click()
      await expect.poll(() => sink.deleted).toEqual([2])
      await expect(page.getByText('Maintenance window deleted')).toBeVisible()
    })

    test('kapsamlı yönetici: "Tüm izlemeler" yok, hedef seçmeden kayıt yok', async ({ page }) => {
      test.setTimeout(120_000)
      const sink = await mockMaintenance(page, { globalAdmin: false })
      const dlg = await openEditor(page)
      await expect(dlg.getByRole('checkbox', { name: 'All monitors (cover everything)' })).toHaveCount(0)
      await dlg.getByRole('textbox', { name: /^Name/ }).fill('Takım içi bakım')
      await pickStart(page, dlg)
      await dlg.getByRole('button', { name: 'Save', exact: true }).click()
      await expect(dlg.locator('[data-slot="mw-targets"]')).toContainText('Select at least one monitor (or all)')
      expect(sink.posts).toHaveLength(0)
      await dlg.locator('[data-slot="mtp-item"]').first().click()
      await dlg.getByRole('button', { name: 'Save', exact: true }).click()
      await expect.poll(() => sink.posts.length, { timeout: 15_000 }).toBe(1)
      expect(sink.posts[0].allMonitors).toBe(false)
      expect(sink.posts[0].targets).toHaveLength(1)
    })
    test('hata avı: yazamadığı pencerede yazma düğmesi yok; listede olmayan eski hedef kayıtta korunur', async ({ page }) => {
      test.setTimeout(120_000)
      const foreign = { ...WINDOWS[0], id: 7, name: 'Başka takımın süren veritabanı bakımı (Kurumsal Ödeme Altyapısı)', status: 'active',
        start_at: ahead(-0.3), next_occurrence: null, team_id: 9, can_edit: false, can_delete: false }
      const own = { ...WINDOWS[0], id: 8, name: 'Kendi takımımın süren bakımı', status: 'active', start_at: ahead(-0.5), next_occurrence: null,
        targets: [{ type: '?', target: 'https://eski-sistem.example.com/odeme/servis/saglik-kontrolu' }, WINDOWS[0].targets[0]], target_count: 2,
        can_edit: true, can_delete: true }
      const sink = await mockMaintenance(page, { windows: [foreign, own] })
      await page.goto('/?tab=maintenance')
      const ownCard = page.locator('[data-slot="mw-active-card"][data-id="8"]')
      const foreignCard = page.locator('[data-slot="mw-active-card"][data-id="7"]')
      await expect(ownCard).toBeVisible({ timeout: 60_000 })
      await expect(foreignCard).toBeVisible()
      await expect(foreignCard.getByRole('button')).toHaveCount(0)
      await expect(page.getByRole('button', { name: `${foreign.name} — Edit`, exact: true })).toHaveCount(0)
      await expect(page.getByRole('button', { name: `${foreign.name} — Delete`, exact: true })).toHaveCount(0)
      await expectLayout(page, '[data-slot="maintenance-page"]', { touch: vp.touch, label: `bakım şeridi @${vp.name}` })

      await ownCard.getByRole('button', { name: /Edit/ }).click()
      const dlg = page.getByRole('dialog', { name: /Edit/ })
      await expect(dlg).toBeVisible()
      const chip = dlg.locator('[data-unlisted="true"]')
      await expect(chip).toHaveCount(1)
      await expect(chip).toContainText('https://eski-sistem.example.com/odeme/servis/saglik-kontrolu')
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `bakım düzenleme @${vp.name}` })
      await dlg.getByRole('button', { name: 'Save', exact: true }).click()
      await expect.poll(() => sink.puts.length, { timeout: 15_000 }).toBe(1)
      expect(sink.puts[0].id).toBe(8)
      expect(sink.puts[0].body.targets.map(({ type, target }) => ({ type, target }))).toEqual([
        { type: '?', target: 'https://eski-sistem.example.com/odeme/servis/saglik-kontrolu' },
        { type: 'http', target: MONITORS.http[0].url },
      ])
    })
  })
}
