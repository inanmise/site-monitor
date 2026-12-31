// Nöbet Rutinleri — izlemeye bağlı görev kanıtı (paket N-B, 2026-12-25) — gerçek tarayıcıda 390 (dokunmatik) / 768
// (dokunmatik) / 1280. Rutin uçları durumlu sahte sunucuyla (`support/oncallRoutineMocks.js`); N-B alanları (görevin izleme
// bağı, kanıt, işaretleme anı sayaçları) gün sayfasına dönüşümle eklenir, N-B uçları (`/items/check`, izleme araması) kancayla
// yanıtlanır.
//  1) Gün: bağlı izleme çipi (uzun gerçekçi ad sararak tam), "Şimdi kontrol et" → POST /items/check gövdesi, satır kanıtı
//     (Sağlıklı, ayrıntı parçaları, özet) yanıttan çizer; ikinci kontrol "kuyrukta" bilgi iletisi verir, kanıt değişmez;
//     otomatik tamamlanmış görev "SiteMonitor (automatic)" adıyla; işaretleme anı sayaçlarında okunamayan değer "—" (asla 0).
//  2) Şablon: görev ayrıntısında "İzleme bağla" → arama (en az iki harf) → seçim → "Otomatik tamamla" → kayıt gövdesi
//     görevin `monitor {type, id, auto_complete}` alanını taşır.
//  3) Ayarlar: sunucu `auto_complete` gönderdiğinde anahtar görünür; açılıp kaydedilir → PUT /settings yalnız o alanı taşır.
// Her adımda sayfa yatay kaymaz, metin kırpılmaz, dokunmatikte hedefler ≥ 40 px. Tam sayfa görüntüsü EN SONDA.
import { test, expect } from '@playwright/test'
import { EN } from '../src/i18n/en.js'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, checkLayout } from './support/layoutAudit.js'
import {
  mockOncallRoutines, OR_TEAM_ID, OR_NOW, OR_TODAY, OR_ME, OR_AYSE,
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

const MON_NAME = 'İnternet Şubesi giriş sayfası — üretim (Ankara veri merkezi, birincil hat / kurumsal müşteri kanalı)'
const MON_TARGET = 'https://internetsubesi.ornekbanka.com.tr/giris/kurumsal-musteri/oturum-ac?kanal=web'
const BATCH_MON = 'Gece batch kuyruğu nabzı — muhasebe kapanış işi (günlük, ana bilgisayar köprüsü)'
const SUMMARY = 'HTTP 200 · 412 ms · sayfada beklenen içerik bulundu; son dağıtımdan sonra yanıt süresi normale döndü.'

const MONITOR = { type: 'http', id: 77, name: MON_NAME, target: MON_TARGET, active: true }

function evidence(extra = {}) {
  return {
    monitor_type: 'http', monitor_id: 77, checked_at: OR_NOW, status: 'up', summary: SUMMARY,
    response_ms: 412, by_name: OR_ME.name, check_id: 9911, ...extra,
  }
}

/** Gün sayfası maddelerini görev kimliğine göre N-B alanlarıyla süsler (yalnız bugünün satırları). */
function decorateItems(node, st) {
  if (Array.isArray(node)) { node.forEach((n) => decorateItems(n, st)); return }
  if (!node || typeof node !== 'object') return
  if (typeof node.task_id === 'string' && node.period_kind === 'DAY' && node.period_key === OR_TODAY) {
    if (node.task_id === 't-disk') {
      node.monitor = { ...clone(MONITOR), auto_complete: true }
      node.can_check = true
      if (st.diskEvidence) node.evidence = clone(st.diskEvidence)
      st.lastItems.set('t-disk', node)
    }
    if (node.task_id === 't-batch') {
      node.monitor = { type: 'heartbeat', id: 31, name: BATCH_MON, target: null, active: true, auto_complete: true }
      node.can_check = false
      node.state = 'DONE'
      node.state_by_name = tx('or.mon.byAuto')
      node.state_by_me = false
      node.state_at = '2026-11-26T06:05:00Z'
      node.evidence = {
        monitor_type: 'heartbeat', monitor_id: 31, checked_at: '2026-11-26T06:04:00Z', status: 'up',
        summary: 'Başarılı sinyal 09:04’te geldi; çalışma 4 dk 12 sn sürdü.', auto: true,
      }
    }
    if (node.task_id === 't-alarm') {
      node.state = 'DONE'
      node.state_by_name = OR_AYSE.name
      node.state_by_me = false
      node.state_at = '2026-11-26T06:30:00Z'
      node.signals_at_tick = [
        { key: 'open_alerts', value: 3 },
        { key: 'down_monitors', value: null, unknown: true },
      ]
    }
  }
  for (const v of Object.values(node)) decorateItems(v, st)
}

async function openRoutines(page, search = '', { before } = {}) {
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
        if (ctx?.date === OR_TODAY) decorateItems(data, ctx.st)
        return data
      },
      // Şablon düzenleyici izleme seçiciyi yalnız sunucu `monitor_refs` gönderince çizer.
      template: (data) => (data && typeof data === 'object'
        ? { ...data, monitor_refs: data.monitor_refs || {} }
        : data),
    },
    hooks: [
      async ({ method, path, body, query, st: s, ok }) => {
        if (method === 'POST' && path === team('/items/check')) {
          s.checkCount = (s.checkCount || 0) + 1
          if (s.checkCount === 1) {
            s.diskEvidence = evidence()
            const base = s.lastItems.get('t-disk')
            await ok({ changed: true, item: base ? { ...clone(base), evidence: clone(s.diskEvidence) } : null })
          } else {
            await ok({ pending: 'queued' })
          }
          return true
        }
        if (method === 'GET' && path === team('/link-search')) {
          const q = String(query?.q || '').toLocaleLowerCase('tr')
          const all = [
            { kind: 'MONITOR', type: 'http', id: 77, name: MON_NAME, target: MON_TARGET, active: true },
            { kind: 'MONITOR', type: 'heartbeat', id: 31, name: BATCH_MON, target: null, active: true },
          ]
          await ok({ items: all.filter((x) => x.name.toLocaleLowerCase('tr').includes(q)), truncated: false })
          return true
        }
        return false
      },
    ],
  })
  st.lastItems = new Map()
  if (typeof before === 'function') before(st)
  await page.goto(`/?tab=oncallroutines${search}`)
  await expect(page.locator(`${PAGE}[data-team="${OR_TEAM_ID}"]`)).toBeVisible({ timeout: 30_000 })
  return st
}

async function finish(page, st, name) {
  expect(st.unknown, 'mock: unrecognised on-call routine endpoints').toEqual([])
  await page.screenshot({ path: test.info().outputPath(`${name}.png`), fullPage: true })
}

/** Sınıflar / taşma: öğenin metni kutusundan taşmaz (kırpılmaz). */
async function expectNotClipped(loc) {
  const box = await loc.evaluate((el) => ({ sw: el.scrollWidth, cw: el.clientWidth, ov: getComputedStyle(el).textOverflow }))
  expect(box.ov).not.toBe('ellipsis')
  expect(box.sw).toBeLessThanOrEqual(box.cw + 1)
}

for (const vp of VIEWPORTS) {
  test.describe(`Nöbet rutinleri izleme kanıtı — ${vp.name} (${vp.width})`, () => {
    test.use({
      viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul',
    })

    test('gün: izleme çipi, şimdi kontrol et → kanıt, kuyrukta bilgisi, otomatik tamamlama, tik anı sayaçları', async ({ page }) => {
      test.setTimeout(150_000)
      const st = await openRoutines(page)

      // 1) Bağlı izleme çipi: uzun ad sararak tam görünür, otomatik tamamlama rozeti
      const disk = page.locator(`[data-slot="or-task"][data-key="DAY:${OR_TODAY}:t-disk"]`)
      const chip = disk.locator('[data-slot="or-task-monitor"]')
      await expect(chip).toHaveAttribute('data-state', 'visible')
      await expect(chip).toHaveAttribute('data-type', 'http')
      const open = chip.locator('[data-slot="or-task-monitor-open"]')
      await expect(open).toContainText(MON_NAME)
      await expectNotClipped(open)
      await expect(chip.locator('[data-slot="or-task-auto"]')).toBeVisible()
      await expect(disk.locator('[data-slot="or-task-evidence"]')).toHaveCount(0)
      await checkLayout(page, `monitor chip ${vp.name}`, PAGE)

      // 2) Şimdi kontrol et → POST gövdesi, kanıt yanıttan çizilir
      const check = chip.locator('[data-slot="or-task-monitor-check"]')
      await expect(check).toHaveAccessibleName(tx('or.mon.checkAria', `HTTP: ${MON_NAME}`))
      await check.click()
      await expect.poll(() => reqs(st, 'POST', team('/items/check')).length).toBe(1)
      expect(reqs(st, 'POST', team('/items/check'))[0].body).toEqual({
        date: OR_TODAY, task_id: 't-disk', period_kind: 'DAY', period_key: OR_TODAY,
      })
      const ev = disk.locator('[data-slot="or-task-evidence"]')
      await expect(ev).toHaveAttribute('data-status', 'up')
      await expect(ev.locator('[data-slot="or-task-evidence-status"]')).toHaveAttribute('data-tone', 'ok')
      await expect(ev.locator('[data-slot="or-task-evidence-status"]')).toHaveText(tx('or.mon.status.up'))
      await expect(ev.locator('[data-slot="or-task-evidence-bit"]').first()).toContainText(tx('or.mon.bit.responseMs', 412))
      await expect(ev.locator('[data-slot="or-task-evidence-summary"]')).toHaveText(SUMMARY)
      await expectNotClipped(ev.locator('[data-slot="or-task-evidence-summary"]'))
      await checkLayout(page, `evidence ${vp.name}`, PAGE)

      // 3) İkinci kontrol: sonuç kuyrukta → bilgi iletisi, kanıt aynı kalır
      await check.click()
      await expect.poll(() => reqs(st, 'POST', team('/items/check')).length).toBe(2)
      await expect(page.getByText(tx('or.mon.pending.queued'))).toBeVisible()
      await expect(ev).toHaveAttribute('data-status', 'up')
      await expect(ev.locator('[data-slot="or-task-evidence-summary"]')).toHaveText(SUMMARY)

      // 4) Otomatik tamamlanmış görev: sistem adına, kanıt "otomatik", kontrol düğmesi yok (can_check false)
      const batch = page.locator(`[data-slot="or-task"][data-key="DAY:${OR_TODAY}:t-batch"]`)
      await expect(batch.locator('[data-slot="or-task-evidence"]')).toHaveAttribute('data-auto', 'true')
      await expect(batch.locator('[data-slot="or-task-evidence"]')).toContainText(tx('or.mon.byAuto'))
      await expect(batch.locator('[data-slot="or-task-monitor-check"]')).toHaveCount(0)
      await expect(batch.locator('[data-slot="or-task-monitor-open"]')).toContainText(BATCH_MON)
      await expectNotClipped(batch.locator('[data-slot="or-task-monitor-open"]'))

      // 5) İşaretleme anı sayaçları: okunan değer sayı, okunamayan "—" (asla 0)
      const alarm = page.locator(`[data-slot="or-task"][data-key="DAY:${OR_TODAY}:t-alarm"]`)
      const ticks = alarm.locator('[data-slot="or-task-signals-at-tick"]')
      await expect(ticks).toBeVisible()
      const known = ticks.locator('[data-slot="or-task-signal-at-tick"][data-key="open_alerts"]')
      await expect(known).toContainText('3')
      await expect(known).not.toHaveAttribute('data-unknown', 'true')
      const unread = ticks.locator('[data-slot="or-task-signal-at-tick"][data-key="down_monitors"]')
      await expect(unread).toHaveAttribute('data-unknown', 'true')
      await expect(unread).toContainText('—')
      await expect(unread).not.toContainText('0')
      await checkLayout(page, `auto + signals ${vp.name}`, PAGE)

      await finish(page, st, `or-evidence-day-${vp.name}`)
    })

    test('şablon: göreve izleme bağla, otomatik tamamla, kayıt gövdesi', async ({ page }) => {
      test.setTimeout(150_000)
      const st = await openRoutines(page, '&or_view=template')
      const editor = page.locator('[data-slot="or-tpl-editor"][data-editable="true"]')
      await expect(editor).toBeVisible({ timeout: 30_000 })
      const disk = editor.locator('[data-slot="or-tpl-task"][data-task="t-disk"]')
      await expect(disk.locator('[data-slot="or-tpl-monitor-badge"]')).toHaveCount(0)
      await disk.locator('[data-slot="or-tpl-task-details"]').click()
      const picker = disk.locator('[data-slot="or-tpl-monitor"]')
      await expect(picker).toHaveAttribute('data-state', 'none')
      await expect(picker.locator('[data-slot="or-tpl-monitor-none"]')).toHaveText(tx('or.mon.tpl.none'))
      // Bağ yokken "Otomatik tamamla" anahtarı hiç çizilmez (yalnız bir izleme bağlanınca gelir)
      await expect(picker.locator('[data-slot="or-tpl-monitor-auto"]')).toHaveCount(0)

      // 1) Ara ve seç
      await picker.locator('[data-slot="or-tpl-monitor-pick"]').click()
      const dialog = page.locator('[data-slot="or-tpl-monitor-dialog"]')
      await expect(dialog).toBeVisible()
      await dialog.locator('[data-slot="or-tpl-monitor-search"]').fill('internet')
      const option = dialog.locator('[data-slot="or-tpl-monitor-option"][data-type="http"][data-id="77"]')
      await expect(option).toBeVisible({ timeout: 10_000 })
      await expect(option).toContainText(MON_NAME)
      await expectNotClipped(option)
      await checkLayout(page, `monitor dialog ${vp.name}`, '[data-slot="or-tpl-monitor-dialog"]')
      const search = reqs(st, 'GET', team('/link-search'))
      expect(search.length).toBeGreaterThan(0)
      expect(search.at(-1).query).toMatchObject({ kind: 'monitor', q: 'internet', scope: 'team' })
      await option.click()
      await expect(dialog).toHaveCount(0)
      await expect(picker).toHaveAttribute('data-state', 'ok')
      await expect(picker.locator('[data-slot="or-tpl-monitor-name"]')).toHaveText(MON_NAME)
      await expectNotClipped(picker.locator('[data-slot="or-tpl-monitor-name"]'))

      // 2) Otomatik tamamla
      const auto = picker.locator('[data-slot="or-tpl-monitor-auto"]')
      await expect(auto).toBeEnabled()
      await auto.click()
      await expect(picker).toHaveAttribute('data-auto', 'true')
      await expect(disk.locator('[data-slot="or-tpl-monitor-badge"]')).toHaveAttribute('data-auto', 'true')
      await checkLayout(page, `monitor picked ${vp.name}`, PAGE)

      // 3) Kayıt gövdesi
      await editor.locator('[data-slot="or-tpl-save"]').click()
      await expect.poll(() => reqs(st, 'PUT', team('/template')).length).toBe(1)
      const body = reqs(st, 'PUT', team('/template'))[0].body
      expect(body.version).toBe(14)
      const task = body.template.sections.flatMap((s) => s.tasks).find((x) => x.id === 't-disk')
      expect(task.monitor).toEqual({ type: 'http', id: 77, auto_complete: true })
      const others = body.template.sections.flatMap((s) => s.tasks).filter((x) => x.id !== 't-disk')
      expect(others.every((x) => x.monitor == null)).toBe(true)
      await expect(editor.locator('[data-slot="or-tpl-savebar"]')).toHaveAttribute('data-dirty', 'false')

      await finish(page, st, `or-evidence-template-${vp.name}`)
    })

    test('ayarlar: otomatik tamamlama anahtarı yalnız o alanı kaydeder', async ({ page }) => {
      test.setTimeout(150_000)
      const st = await openRoutines(page, '&or_view=settings', { before: (s) => { s.settings.auto_complete = false } })
      const settings = page.locator('[data-slot="or-settings"][data-editable="true"]')
      await expect(settings).toBeVisible({ timeout: 30_000 })
      const sw = settings.locator('[data-slot="or-set-auto-complete"]')
      await expect(sw).toBeVisible()
      await expect(sw).toHaveAttribute('aria-checked', 'false')
      await expect(settings).toContainText(tx('or.set.autoCompleteHint'))
      await sw.click()
      await expect(sw).toHaveAttribute('aria-checked', 'true')
      await checkLayout(page, `auto-complete setting ${vp.name}`, PAGE)

      const saveBar = page.locator('[data-slot="settings-save-bar"]')
      await expect(saveBar).toHaveAttribute('data-dirty', 'true')
      await saveBar.getByRole('button', { name: EN['settings.save'], exact: true }).click()
      await expect.poll(() => reqs(st, 'PUT', team('/settings')).length).toBe(1)
      expect(reqs(st, 'PUT', team('/settings'))[0].body).toEqual({ version: 5, settings: { auto_complete: true } })
      await expect(page.getByText(tx('or.set.saved'))).toBeVisible()
      await expect(saveBar).not.toHaveAttribute('data-dirty', 'true')

      await finish(page, st, `or-evidence-settings-${vp.name}`)
    })
  })
}
