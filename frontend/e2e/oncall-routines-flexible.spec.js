// Nöbet Rutinleri — esnek görevler (paket N-A, 2026-12-24) — gerçek tarayıcıda 390 (dokunmatik) / 768 (dokunmatik) / 1280.
// Rutin uçları durumlu sahte sunucuyla (`support/oncallRoutineMocks.js`); esnek alanlar bu dosyada şablona ve gün sayfasına
// eklenir (sahte sunucunun gün sayfası yalnız DAILY görevleri listeler).
//  1) Şablon: bir günlük göreve koşul seçilir (ipucu koşulu anlatır); tek seferlik seçilen görevde gün alanı çıkar, gün
//     seçilmeden kayıt İSTEK GÖNDERMEZ ve hata alanın altında; günü geçmiş tek seferlik görev katlanır grupta durur,
//     kaldırılabilir; kayıt gövdesi koşulu taşır, kaldırılan görevi taşımaz.
//  2) Gün: tek seferlik ve koşullu rozetleri, denetlenemeyen koşulun notu; "Yalnız bugün için görev ekle" penceresi ekrana
//     sığar, NORMAL şablon kaydını gönderir (sürüm 14, ONCE + bugünün günü, seçilen bölüm, zorunlu değil).
// Her adımda sayfa yatay kaymaz, metin kırpılmaz, dokunmatikte hedefler ≥ 40 px. Tam sayfa görüntüsü EN SONDA.
import { test, expect } from '@playwright/test'
import { EN } from '../src/i18n/en.js'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, checkLayout, expectInViewport } from './support/layoutAudit.js'
import { mockOncallRoutines, OR_TEAM_ID, OR_NOW, OR_TODAY } from './support/oncallRoutineMocks.js'

const PAGE = '[data-slot="or-page"]'
const API = '/api/oncall-routines'

function tx(key, ...args) {
  const s = EN[key]
  if (typeof s !== 'string') throw new Error(`EN key missing: ${key}`)
  return args.reduce((acc, a, i) => acc.split(`{${i}}`).join(String(a)), s)
}

const reqs = (st, method, path) => st.requests.filter((r) => r.method === method && r.path === `${API}${path}`)
const team = (sub) => `/teams/${OR_TEAM_ID}${sub}`

const PAST_ONCE_TITLE = 'Ekim sürüm geçişi sonrası giriş sayfası ve ödeme adımlarının uçtan uca elle denenmesi (tek seferlik)'
const TODAY_TITLE = 'Yeni mobil sürüm yayınından sonra giriş, bakiye ve havale ekranlarının üretimde elle kontrol edilmesi'

/** Esnek alanlar: gün sayfasındaki maddeler görev kimliğine göre süslenir. */
const DAY_FLEX = Object.freeze({
  't-mail': { once_date: OR_TODAY },
  't-disk': { condition: 'AFTER_CRITICAL_ALERT', condition_state: 'U' },
  't-batch': { condition: 'AFTER_HOLIDAY', condition_state: 'Y' },
})

function decorateDay(node) {
  if (Array.isArray(node)) { node.forEach(decorateDay); return }
  if (!node || typeof node !== 'object') return
  if (typeof node.task_id === 'string' && node.period_kind === 'DAY' && DAY_FLEX[node.task_id]) {
    Object.assign(node, DAY_FLEX[node.task_id])
    if (node.condition_state === 'U') node.required = false
  }
  for (const v of Object.values(node)) decorateDay(v)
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
  const st = await mockOncallRoutines(page, {
    transform: { day: (data) => { decorateDay(data); return data } },
  })
  // Günü geçmiş tek seferlik görev (katlanır grupta durmalı)
  const inside = st.template.sections.find((s) => s.id === 's-gun-ici')
  inside.tasks.push({
    id: 't-eski-tek', title: PAST_ONCE_TITLE, description: '', links: [], signals: [], required: true, active: true,
    frequency: 'ONCE', once_date: '2026-10-15', weekday: null, monthly_rule: null, month_day: null, nth: null,
    window_from: null, window_to: null,
  })
  await page.goto(`/?tab=oncallroutines${search}`)
  await expect(page.locator(`${PAGE}[data-team="${OR_TEAM_ID}"]`)).toBeVisible({ timeout: 30_000 })
  return st
}

async function finish(page, st, name) {
  expect(st.unknown, 'mock: unrecognised on-call routine endpoints').toEqual([])
  await page.screenshot({ path: test.info().outputPath(`${name}.png`), fullPage: true })
}

for (const vp of VIEWPORTS) {
  test.describe(`Nöbet rutinleri esnek görevler — ${vp.name} (${vp.width})`, () => {
    test.use({
      viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul',
    })

    test('şablon: koşul, tek seferlik gün zorunlu, geçmiş tek seferlik grup', async ({ page }) => {
      test.setTimeout(150_000)
      const st = await openRoutines(page, '&or_view=template')
      const editor = page.locator('[data-slot="or-tpl-editor"][data-editable="true"]')
      await expect(editor).toBeVisible({ timeout: 30_000 })

      // 1) Koşul: disk görevi yalnız dün kritik alarm açıldıysa
      const disk = editor.locator('[data-slot="or-tpl-task"][data-task="t-disk"]')
      await disk.locator('[data-slot="or-tpl-condition"] select').selectOption('AFTER_CRITICAL_ALERT')
      await expect(disk.locator('[data-slot="or-tpl-condition"]')).toHaveAttribute('data-value', 'AFTER_CRITICAL_ALERT')
      await expect(disk.locator('[data-slot="or-tpl-freq-hint"]')).toHaveText(tx('or.tpl.condHint.AFTER_CRITICAL_ALERT'))

      // 2) Tek seferlik: gün alanı çıkar, koşul alanı gider; gün seçilmeden kayıt istek göndermez
      const backup = editor.locator('[data-slot="or-tpl-task"][data-task="t-yedek"]')
      await backup.getByRole('button', { name: tx('or.freq.ONCE'), exact: true }).click()
      await expect(backup.locator('[data-slot="or-tpl-frequency"]')).toHaveAttribute('data-value', 'ONCE')
      await expect(backup.locator('[data-slot="or-tpl-once-date"]')).toBeVisible()
      await expect(backup.locator('[data-slot="or-tpl-condition"]')).toHaveCount(0)
      await expect(backup.locator('[data-slot="or-tpl-freq-hint"]')).toHaveText(tx('or.tpl.freqHint.ONCE'))
      await editor.locator('[data-slot="or-tpl-save"]').click()
      await expect(editor.locator('[data-field="template.s-gun-ici.t-yedek.once_date"]')).toContainText(tx('or.tpl.v.onceDate'))
      await expect(editor.locator('[data-slot="or-tpl-invalid"]')).toBeVisible()
      expect(reqs(st, 'PUT', team('/template'))).toHaveLength(0)
      await checkLayout(page, `once date ${vp.name}`, PAGE)

      // Günlüğe geri: hata kalkar
      await backup.getByRole('button', { name: tx('or.freq.DAILY'), exact: true }).click()
      await expect(backup.locator('[data-slot="or-tpl-once-date"]')).toHaveCount(0)
      await expect(editor.locator('[data-slot="or-tpl-invalid"]')).toHaveCount(0)

      // 3) Günü geçmiş tek seferlik görev etkin listede yok, katlanır grupta; kaldırılır
      await expect(editor.locator('[data-slot="or-tpl-task"][data-task="t-eski-tek"]')).toHaveCount(0)
      const past = editor.locator('[data-slot="or-tpl-section"][data-section="s-gun-ici"] [data-slot="or-tpl-past-once"]')
      await expect(past).toBeVisible()
      await past.locator('[data-slot="or-tpl-past-once-toggle"]').click()
      const item = past.locator('[data-slot="or-tpl-past-once-item"][data-task="t-eski-tek"]')
      await expect(item).toContainText(PAST_ONCE_TITLE)
      await checkLayout(page, `past once ${vp.name}`, PAGE)
      await item.locator('[data-slot="or-tpl-past-once-remove"]').click()
      await expect(past).toHaveCount(0)

      // 4) Kayıt gövdesi
      await editor.locator('[data-slot="or-tpl-save"]').click()
      await expect.poll(() => reqs(st, 'PUT', team('/template')).length).toBe(1)
      const body = reqs(st, 'PUT', team('/template'))[0].body
      expect(body.version).toBe(14)
      const inside = body.template.sections.find((s) => s.id === 's-gun-ici')
      expect(inside.tasks.map((x) => x.id)).toEqual(['t-disk', 't-sertifika', 't-yedek'])
      expect(inside.tasks[0]).toMatchObject({ frequency: 'DAILY', condition: 'AFTER_CRITICAL_ALERT' })
      expect(inside.tasks[2].frequency).toBe('DAILY')
      expect(inside.tasks[2].once_date ?? null).toBeNull()
      await expect(editor.locator('[data-slot="or-tpl-savebar"]')).toHaveAttribute('data-dirty', 'false')

      await finish(page, st, `or-flex-template-${vp.name}`)
    })

    test('gün: rozetler, denetlenemeyen koşul notu, yalnız bugün için görev ekle', async ({ page }) => {
      test.setTimeout(150_000)
      const st = await openRoutines(page)

      // Rozetler ve not
      const mail = page.locator(`[data-slot="or-task"][data-key="DAY:${OR_TODAY}:t-mail"]`)
      await expect(mail.locator('[data-slot="or-task-once"]')).toHaveText(tx('or.task.once'))
      const disk = page.locator(`[data-slot="or-task"][data-key="DAY:${OR_TODAY}:t-disk"]`)
      const diskCond = disk.locator('[data-slot="or-task-cond"]')
      await expect(diskCond).toHaveAttribute('data-cond', 'AFTER_CRITICAL_ALERT')
      await expect(diskCond).toHaveAttribute('data-cond-state', 'U')
      await expect(disk.locator('[data-slot="or-task-cond-unknown"]')).toContainText(tx('or.task.condUnknown'))
      const batch = page.locator(`[data-slot="or-task"][data-key="DAY:${OR_TODAY}:t-batch"]`)
      await expect(batch.locator('[data-slot="or-task-cond"]')).toHaveText(tx('or.task.cond.AFTER_HOLIDAY'))
      await expect(batch.locator('[data-slot="or-task-cond-unknown"]')).toHaveCount(0)
      await checkLayout(page, `day badges ${vp.name}`, PAGE)

      // "Yalnız bugün" penceresi
      await page.locator('[data-slot="or-today-task-open"]').click()
      const dlg = page.locator('[data-slot="or-today-task"]')
      await expect(dlg).toHaveAttribute('data-phase', 'ready')
      // Başlıksız ekle → alan altında hata, istek yok
      await page.locator('[data-slot="or-today-task-save"]').click()
      await expect(dlg).toContainText(tx('or.todayTask.titleRequired'))
      expect(reqs(st, 'PUT', team('/template'))).toHaveLength(0)

      await dlg.locator('[data-slot="or-today-task-title"]').fill(TODAY_TITLE)
      await dlg.locator('[data-slot="or-today-task-section"]').selectOption('s-gun-ici')
      await dlg.locator('[data-slot="or-today-task-required"]').click()
      await checkLayout(page, `today dialog ${vp.name}`, '[role="dialog"]')
      await expectInViewport(page.locator('[role="dialog"]').last(), vp, 'today task dialog')

      await page.locator('[data-slot="or-today-task-save"]').click()
      await expect.poll(() => reqs(st, 'PUT', team('/template')).length).toBe(1)
      const body = reqs(st, 'PUT', team('/template'))[0].body
      expect(body.version).toBe(14)
      expect(body.source).toBe('EDITOR')
      const inside = body.template.sections.find((s) => s.id === 's-gun-ici')
      const added = inside.tasks[inside.tasks.length - 1]
      expect(added).toMatchObject({ title: TODAY_TITLE, frequency: 'ONCE', once_date: OR_TODAY, required: false, active: true })
      // Başka görevler korunur (yalnız ekleme)
      expect(inside.tasks.map((x) => x.id)).toEqual(expect.arrayContaining(['t-disk', 't-sertifika', 't-yedek', 't-eski-tek']))
      await expect(dlg).toHaveCount(0)
      await expect(page.getByText(tx('or.todayTask.added', TODAY_TITLE))).toBeVisible()

      await finish(page, st, `or-flex-day-${vp.name}`)
    })
  })
}
