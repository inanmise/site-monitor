// Nöbet Rutinleri — vardiyalar ve görev ataması (paket N-C, 2026-12-24) — gerçek tarayıcıda 390 (dokunmatik) / 768
// (dokunmatik) / 1280. Rutin uçları durumlu sahte sunucuyla (`support/oncallRoutineMocks.js`); vardiya alanları ve N-C uçları
// (vardiya notu, göreve kişi atama, vardiya devralma) bu dosyada kancalarla yanıtlanır.
//  1) Şablon: iki vardiya eklenir (ikincinin başlangıcı öncekinin bitişiyle dolar), çakışan saat kayıtta İSTEK GÖNDERMEZ ve
//     hata ikinci vardiyanın başlangıç alanının altındadır; düzeltilir, bir günlük görev vardiyaya bağlanır; kayıt gövdesi
//     vardiyaları ve görevin `shift_id`'sini taşır.
//  2) Gün: "Vardiyalar" kartı (şu anki vardiya, önceki vardiyanın notu, sorumlu, ilerleme), görev satırında vardiya ve "Sana
//     atandı" çipleri; görev menüsünden "Göreve kişi ata" → kişi seç → PUT /items/assignee gövdesi, satır yeni kişiyi gösterir;
//     vardiya devir notu yazılır → PUT …/shifts/{id}/note; akşam vardiyası "Vardiyayı ben devralıyorum" → SHIFT ataması.
// Her adımda sayfa yatay kaymaz, metin kırpılmaz, dokunmatikte hedefler ≥ 40 px. Tam sayfa görüntüsü EN SONDA.
import { test, expect } from '@playwright/test'
import { EN } from '../src/i18n/en.js'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, checkLayout } from './support/layoutAudit.js'
import {
  mockOncallRoutines, OR_TEAM_ID, OR_NOW, OR_TODAY, OR_ME, OR_AYSE, OR_MEHMET, OR_TITLES,
} from './support/oncallRoutineMocks.js'

const PAGE = '[data-slot="or-page"]'
const API = '/api/oncall-routines'

function tx(key, ...args) {
  const s = EN[key]
  if (typeof s !== 'string') throw new Error(`EN key missing: ${key}`)
  return args.reduce((acc, a, i) => acc.split(`{${i}}`).join(String(a)), s)
}

const reqs = (st, method, path) => st.requests.filter((r) => r.method === method && r.path === `${API}${path}`)
const team = (sub) => `/teams/${OR_TEAM_ID}${sub}`
const clone = (v) => JSON.parse(JSON.stringify(v))

const MORNING = 'Sabah vardiyası — birinci hat (gündüz)'
const EVENING = 'Akşam vardiyası — ikinci hat (gece)'
const PREV_NOTE = 'Gece 03:10 batch işi yeniden başlatıldı; sabah ilk iş yedekleme raporunu ve kuyruk derinliğini kontrol edin.'
const MY_NOTE = 'Disk doluluğu %81; arşiv temizliği 15:00 sonrası planlandı, akşam vardiyası sonucu kontrol etsin.'

const person = (p, extra = {}) => ({ user_id: p.user_id, name: p.name, is_me: p.user_id === OR_ME.user_id, active: true, ...extra })

/** Gün sayfasına eklenen vardiyalar (sunucu biçimi). `st.shiftTaken` → akşam vardiyası bende (TAKEOVER_SHIFT). */
function shiftsWire(st) {
  return [
    {
      id: 'sh-sabah', name: MORNING, start: '08:00', end: '16:00', crosses_midnight: false, current: true, total: 2, pending: 1,
      responsible: person(OR_ME, { source: 'SCHEDULE' }), can_write_note: true,
      note: st.shiftNote || { note: '', note_version: 0, note_by_name: null, note_at: null },
      previous_note: {
        note: PREV_NOTE, note_version: 2, note_by_name: OR_MEHMET.name, note_at: '2026-11-25T20:58:00Z',
        shift_id: 'sh-aksam', shift_name: EVENING, day: '2026-11-25',
      },
    },
    {
      id: 'sh-aksam', name: EVENING, start: '16:00', end: '00:00', crosses_midnight: true, current: false, total: 1, pending: 1,
      responsible: st.shiftTaken
        ? person(OR_ME, { source: 'TAKEOVER_SHIFT', assignment: { scope: 'SHIFT', key: `${OR_TODAY}~sh-aksam`, by_name: OR_ME.name, at: OR_NOW } })
        : person(OR_AYSE, { source: 'SCHEDULE' }),
      can_write_note: false, note: { note: '', note_version: 0, note_by_name: null, note_at: null }, previous_note: null,
    },
  ]
}

/** Görev kimliğine göre vardiya / atanan: t-disk sabah vardiyasında ve bana atanmış, t-yedek akşam vardiyasında. */
function decorateItems(node, st) {
  if (Array.isArray(node)) { node.forEach((n) => decorateItems(n, st)); return }
  if (!node || typeof node !== 'object') return
  if (typeof node.task_id === 'string' && node.period_kind === 'DAY') {
    if (node.task_id === 't-disk') {
      node.shift_id = 'sh-sabah'
      node.assignee = { ...person(OR_ME), source: 'template' }
    }
    if (node.task_id === 't-yedek') {
      node.shift_id = 'sh-aksam'
      if (st.yedekAssignee) node.assignee = clone(st.yedekAssignee)
    }
    // Önceki iş gününün kaçan görevleri de aynı görev kimliğini taşır: yalnız bugünün satırını sakla
    if (node.period_key === OR_TODAY) st.lastItems.set(node.task_id, node)
  }
  for (const v of Object.values(node)) decorateItems(v, st)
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
    transform: {
      day: (data, ctx) => {
        if (ctx?.date === OR_TODAY) {
          data.shifts = shiftsWire(ctx.st)
          decorateItems(data, ctx.st)
        }
        return data
      },
    },
    hooks: [
      async ({ method, path, body, st: s, ok }) => {
        if (method === 'PUT' && path === team('/items/assignee')) {
          const base = s.lastItems.get(body?.task_id)
          s.yedekAssignee = body?.user_id ? { ...person(OR_AYSE), source: 'day' } : null
          const item = base ? { ...clone(base), assignee: s.yedekAssignee, version: (base.version || 1) + 1 } : null
          await ok({ changed: true, item })
          return true
        }
        if (method === 'PUT' && path === team(`/days/${OR_TODAY}/shifts/sh-sabah/note`)) {
          s.shiftNote = {
            note: body?.note ?? '', note_version: (Number(body?.note_version) || 0) + 1, note_by_name: OR_ME.name, note_at: OR_NOW,
          }
          await ok({ changed: true, ...s.shiftNote })
          return true
        }
        if (method === 'POST' && path === team('/assignments') && body?.scope === 'SHIFT') {
          s.shiftTaken = true
          await ok({ shift_id: 'sh-aksam', shift_responsible: person(OR_ME, { source: 'TAKEOVER_SHIFT' }) })
          return true
        }
        return false
      },
    ],
  })
  st.lastItems = new Map()
  await page.goto(`/?tab=oncallroutines${search}`)
  await expect(page.locator(`${PAGE}[data-team="${OR_TEAM_ID}"]`)).toBeVisible({ timeout: 30_000 })
  return st
}

async function finish(page, st, name) {
  expect(st.unknown, 'mock: unrecognised on-call routine endpoints').toEqual([])
  await page.screenshot({ path: test.info().outputPath(`${name}.png`), fullPage: true })
}

for (const vp of VIEWPORTS) {
  test.describe(`Nöbet rutinleri vardiyalar — ${vp.name} (${vp.width})`, () => {
    test.use({
      viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul',
    })

    test('şablon: vardiya ekle, çakışma alanın altında, görevi vardiyaya bağla', async ({ page }) => {
      test.setTimeout(150_000)
      const st = await openRoutines(page, '&or_view=template')
      const editor = page.locator('[data-slot="or-tpl-editor"][data-editable="true"]')
      await expect(editor).toBeVisible({ timeout: 30_000 })
      const card = editor.locator('[data-slot="or-tpl-shifts"]')
      await expect(card).toHaveAttribute('data-count', '0')
      await expect(card.locator('[data-slot="or-tpl-shifts-hint"]')).toHaveText(tx('or.shift.hintNone'))

      // 1) İki vardiya: ilki 08:00 ile başlar, ikincinin başlangıcı ilkinin bitişiyle dolar
      await card.locator('[data-slot="or-tpl-add-shift"]').click()
      const rows = card.locator('[data-slot="or-tpl-shift"]')
      await expect(rows).toHaveCount(1)
      const first = rows.nth(0)
      await expect(first.locator('input[type="time"]').nth(0)).toHaveValue('08:00')
      await first.locator('input').nth(0).fill(MORNING)
      await first.locator('input[type="time"]').nth(1).fill('16:30')
      await card.locator('[data-slot="or-tpl-add-shift"]').click()
      await expect(rows).toHaveCount(2)
      const second = rows.nth(1)
      await expect(second.locator('input[type="time"]').nth(0)).toHaveValue('16:30')
      await second.locator('input').nth(0).fill(EVENING)
      await second.locator('input[type="time"]').nth(0).fill('16:00')
      await second.locator('input[type="time"]').nth(1).fill('00:00')
      await expect(second.locator('[data-slot="or-tpl-shift-midnight"]')).toHaveText(tx('or.shift.midnight'))
      const id1 = await first.getAttribute('data-shift')
      const id2 = await second.getAttribute('data-shift')
      expect(id1).toBeTruthy()
      expect(id2).toBeTruthy()

      // 2) Çakışma: kayıt istek göndermez, hata ikinci vardiyanın başlangıç alanının altında
      await editor.locator('[data-slot="or-tpl-save"]').click()
      await expect(editor.locator(`[data-field="template.shifts.${id2}.start"]`)).toContainText(tx('or.tpl.v.shiftOverlap', MORNING))
      expect(reqs(st, 'PUT', team('/template'))).toHaveLength(0)
      await checkLayout(page, `shift overlap ${vp.name}`, PAGE)

      // Düzelt: sabah 16:00'da biter
      await first.locator('input[type="time"]').nth(1).fill('16:00')
      await expect(editor.locator(`[data-field="template.shifts.${id2}.start"]`)).not.toContainText(tx('or.tpl.v.shiftOverlap', MORNING))

      // 3) Günlük disk görevi sabah vardiyasına; haftalık görevde vardiya seçimi yok
      const disk = editor.locator('[data-slot="or-tpl-task"][data-task="t-disk"]')
      await disk.locator('[data-slot="or-tpl-task-shift"] select').selectOption(id1)
      await expect(disk.locator('[data-slot="or-tpl-task-shift"]')).toHaveAttribute('data-value', id1)
      await expect(first.locator('[data-slot="or-tpl-shift-tasks"]')).toHaveText(tx('or.shift.taskCount.one', 1))
      await expect(editor.locator('[data-slot="or-tpl-task"][data-task="t-erisim"] [data-slot="or-tpl-task-shift"]')).toHaveCount(0)
      await checkLayout(page, `shift bound ${vp.name}`, PAGE)

      // 4) Kayıt gövdesi
      await editor.locator('[data-slot="or-tpl-save"]').click()
      await expect.poll(() => reqs(st, 'PUT', team('/template')).length).toBe(1)
      const body = reqs(st, 'PUT', team('/template'))[0].body
      expect(body.version).toBe(14)
      expect(body.template.shifts).toEqual([
        { id: id1, name: MORNING, start: '08:00', end: '16:00' },
        { id: id2, name: EVENING, start: '16:00', end: '00:00' },
      ])
      const inside = body.template.sections.find((s) => s.id === 's-gun-ici')
      expect(inside.tasks.find((x) => x.id === 't-disk').shift_id).toBe(id1)
      expect(inside.tasks.find((x) => x.id === 't-yedek').shift_id ?? null).toBeNull()
      await expect(editor.locator('[data-slot="or-tpl-savebar"]')).toHaveAttribute('data-dirty', 'false')

      await finish(page, st, `or-shifts-template-${vp.name}`)
    })

    test('gün: vardiyalar kartı, görev ataması, devir notu, vardiyayı devralma', async ({ page }) => {
      test.setTimeout(150_000)
      const st = await openRoutines(page)

      // 1) Vardiyalar kartı
      const panel = page.locator('[data-slot="or-shifts"]')
      await expect(panel).toBeVisible()
      const morning = panel.locator('[data-slot="or-shift"][data-shift="sh-sabah"]')
      const evening = panel.locator('[data-slot="or-shift"][data-shift="sh-aksam"]')
      await expect(morning).toHaveAttribute('data-current', 'true')
      await expect(morning.locator('[data-slot="or-shift-now"]')).toHaveText(tx('or.shift.now'))
      await expect(morning.locator('[data-slot="or-shift-name"]')).toHaveText(MORNING)
      await expect(morning.locator('[data-slot="or-shift-prev-note"]')).toContainText(PREV_NOTE)
      await expect(morning.locator('[data-slot="or-shift-progress"]')).toHaveText(tx('or.shift.progress', 1, 2))
      await expect(evening.locator('[data-slot="or-shift-source"]')).toHaveText(tx('or.resp.source.SCHEDULE'))
      await expect(evening).toContainText(OR_AYSE.name)
      await checkLayout(page, `shifts card ${vp.name}`, PAGE)

      // 2) Görev satırı çipleri
      const disk = page.locator(`[data-slot="or-task"][data-key="DAY:${OR_TODAY}:t-disk"]`)
      await expect(disk.locator('[data-slot="or-task-shift"]')).toContainText(MORNING)
      const mine = disk.locator('[data-slot="or-task-assignee"]')
      await expect(mine).toHaveAttribute('data-me', 'true')
      await expect(mine).toContainText(tx('or.assignTask.toYou'))

      // 3) Göreve kişi ata: yedek görevi Ayşe'ye
      const backup = page.locator(`[data-slot="or-task"][data-key="DAY:${OR_TODAY}:t-yedek"]`)
      await expect(backup.locator('[data-slot="or-task-assignee"]')).toHaveCount(0)
      await page.getByRole('button', { name: `${OR_TITLES.backup} — ${tx('or.task.more')}`, exact: true }).click()
      await page.getByRole('menuitem', { name: tx('or.assignTask.menu') }).click()
      const assign = backup.locator('[data-slot="or-task-assign"]')
      await expect(assign).toBeVisible()
      // Kişi seçmeden kaydetmek: alanın altında uyarı, istek yok
      await assign.locator('[data-slot="or-task-assign-save"]').click()
      await expect(assign.locator('[data-slot="or-task-assign-error"]')).toHaveText(tx('or.resp.pickPerson'))
      expect(reqs(st, 'PUT', team('/items/assignee'))).toHaveLength(0)
      await assign.getByRole('combobox').click()
      await page.getByRole('option', { name: OR_AYSE.name }).click()
      await checkLayout(page, `task assign ${vp.name}`, PAGE)
      await assign.locator('[data-slot="or-task-assign-save"]').click()
      await expect.poll(() => reqs(st, 'PUT', team('/items/assignee')).length).toBe(1)
      expect(reqs(st, 'PUT', team('/items/assignee'))[0].body).toEqual({
        date: OR_TODAY, task_id: 't-yedek', period_kind: 'DAY', period_key: OR_TODAY, user_id: String(OR_AYSE.user_id),
      })
      await expect(assign).toHaveCount(0)
      const theirs = backup.locator('[data-slot="or-task-assignee"]')
      await expect(theirs).toHaveAttribute('data-me', 'false')
      await expect(theirs).toContainText(OR_AYSE.name)
      await expect(page.getByText(tx('or.assignTask.saved'))).toBeVisible()

      // 4) Vardiya devir notu (sabah vardiyasının sorumlusu benim)
      const note = morning.locator('[data-slot="or-shift-note"] textarea')
      await note.fill(MY_NOTE)
      await expect.poll(() => reqs(st, 'PUT', team(`/days/${OR_TODAY}/shifts/sh-sabah/note`)).length, { timeout: 10_000 }).toBe(1)
      expect(reqs(st, 'PUT', team(`/days/${OR_TODAY}/shifts/sh-sabah/note`))[0].body).toEqual({ note: MY_NOTE, note_version: 0 })
      // Akşam vardiyasının notunu yalnız sorumlusu yazar: boş not alanı çizilmez
      await expect(evening.locator('[data-slot="or-shift-note"]')).toHaveCount(0)

      // 5) Akşam vardiyasını devral
      await evening.locator('[data-slot="or-shift-menu"] button').click()
      await page.getByRole('menuitem', { name: tx('or.shift.takeSelf') }).click()
      await expect.poll(() => reqs(st, 'POST', team('/assignments')).length).toBe(1)
      expect(reqs(st, 'POST', team('/assignments'))[0].body).toEqual({
        scope: 'SHIFT', key: `${OR_TODAY}~sh-aksam`, user_id: OR_ME.user_id,
      })
      await expect(evening.locator('[data-slot="or-shift-source"]')).toHaveText(tx('or.resp.source.TAKEOVER_SHIFT'))
      await expect(page.getByText(tx('or.shift.took'))).toBeVisible()
      await checkLayout(page, `shift taken ${vp.name}`, PAGE)

      await finish(page, st, `or-shifts-day-${vp.name}`)
    })
  })
}
