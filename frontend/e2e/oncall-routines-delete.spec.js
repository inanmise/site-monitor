// Nöbet Rutinleri — SİLME / GERİ GETİRME + sayfa içi REHBER (2026-12-02). Gerçek tarayıcıda 390 (dokunmatik) / 768 (dokunmatik)
// / 1280. Rutin uçları durumlu sahte sunucuyla (`support/oncallRoutineMocks.js`); silme durumu bu spesifikasyonun kancalarıyla
// (`hooks`) ve yanıt dönüştürücüleriyle (`transform`) eklenir:
//  1) Yönetici: Ayarlar → "Delete routine" (onay penceresi neyin durup neyin korunduğunu söyler) → sayfanın üstünde silinme
//     bandı (kim / ne zaman), gün salt okunur; "Restore" → bant kalkar, gün yeniden okunur. Gövdeler / istek sayıları sözleşmeyle.
//  2) Üye (can_restore yok): bant yalnız bilgi ("your team manager can restore"), düğme yok.
//  3) "Start afresh": onaylı; şablon görünümüne geçer.
//  4) Rehber: ilk ziyarette açık, "Hide the guide" → yeniden yüklemede kapalı, tek satırla yeniden açılır; haftalık görev bölümü
//     ve örneği sığar.
// Her adımda (layoutAudit): sayfa yatay kaymaz, ad / uzun metin kırpılmaz, dokunmatikte hedefler ≥ 40 px. Tam sayfa görüntüsü
// EN SONDA alınır (fullPage görüntüsü Chromium'un dokunmatik öykünmesini sıfırlar).
import { test, expect } from '@playwright/test'
import { EN } from '../src/i18n/en.js'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, checkLayout } from './support/layoutAudit.js'
import { mockOncallRoutines, OR_TEAM_ID, OR_TEAM_NAME, OR_NOW, OR_SELIN } from './support/oncallRoutineMocks.js'

const PAGE = '[data-slot="or-page"]'
const API = '/api/oncall-routines'
const DELETED_AT = '2026-11-25T06:15:00Z'   // İstanbul 25.11.2026 09:15

/** EN sözlükten metin; `{0}` `{1}` … yer tutucuları sırayla doldurulur. Anahtar yoksa test hemen düşer. */
function tx(key, ...args) {
  const s = EN[key]
  if (typeof s !== 'string') throw new Error(`EN key missing: ${key}`)
  return args.reduce((acc, a, i) => acc.split(`{${i}}`).join(String(a)), s)
}

/**
 * Silme durumunu sahte sunucuya ekler: `st.del` = null (silinmemiş) | { at, by_name }. `canRestore` = oturumdaki kişi geri
 * getirebilir mi (yönetici). Silmek / geri getirmek / sıfırdan başlamak durumu değiştirir.
 */
function deletionMock({ initial = null, canRestore = true } = {}) {
  const box = { del: initial ? { ...initial } : null, calls: [] }
  const wire = () => (box.del ? { ...box.del, can_restore: canRestore } : null)
  const transform = {
    overview: (data) => {
      data.teams = data.teams.map((t) => (t.team_id === OR_TEAM_ID
        ? { ...t, deleted: wire(), ...(box.del ? { can_work: false, can_edit_template: false } : {}) }
        : { ...t, deleted: null }))
      return data
    },
    template: (data) => ({
      ...data, deleted: wire(), can_delete: canRestore,
      ...(box.del ? { can_edit_template: false } : {}),
    }),
    day: (data) => ({
      ...data, deleted: wire(),
      ...(box.del ? { can_work: false, locked_reason: 'DELETED', editable: false } : {}),
    }),
  }
  const hooks = [async ({ method, path, ok, fail }) => {
    const m = /^\/teams\/(\d+)\/(delete|restore|start-fresh)$/.exec(path)
    if (!m || method !== 'POST') return false
    box.calls.push(m[2])
    if (!canRestore) { await fail(403, 'FORBIDDEN', 'mock: not a manager'); return true }
    if (m[2] === 'delete') {
      const changed = !box.del
      if (changed) box.del = { at: DELETED_AT, by_name: OR_SELIN.name }
      await ok({ changed, deleted: true, deleted_at: box.del.at, deleted_by_name: box.del.by_name })
      return true
    }
    if (m[2] === 'restore') {
      const changed = !!box.del
      box.del = null
      await ok({ changed, deleted: false })
      return true
    }
    if (!box.del) { await fail(409, 'ROUTINE_NOT_DELETED', 'mock: not deleted'); return true }
    box.del = null
    await ok({ changed: true, deleted: false, template_version: 15, tasks_active: 0 })
    return true
  }]
  return { box, transform, hooks }
}

/** Saat sabit (İstanbul 11:41), dil İngilizce; sayfa açılır. `guideClosed` = rehber kapalı başlasın (rehber testi dışında). */
async function boot(page, { del, search = '', guideClosed = true } = {}) {
  await page.clock.setFixedTime(new Date(OR_NOW))
  await page.addInitScript((closed) => {
    try {
      localStorage.setItem('site-monitor-lang', 'en')
      if (closed) {
        // Rehber kişisel anahtarı: sahip bilinmiyorsa taban, biliniyorsa `:<sahip>` — ikisi de yazılır
        localStorage.setItem('sm.or.guide', 'closed')
        const owner = localStorage.getItem('sm.storage.owner')
        if (owner) localStorage.setItem(`sm.or.guide:${owner}`, 'closed')
        localStorage.setItem('sm.or.guide:demo', 'closed')
      }
    } catch { /* depolama yok */ }
  }, guideClosed)
  await mockApi(page)
  const st = await mockOncallRoutines(page, del ? { transform: del.transform, hooks: del.hooks } : {})
  await page.goto(`/?tab=oncallroutines${search}`)
  await expect(page.locator(`${PAGE}[data-team="${OR_TEAM_ID}"]`)).toBeVisible({ timeout: 30_000 })
  return st
}

async function confirmDialog(page, buttonText) {
  const dlg = page.locator('[data-slot="alert-dialog-content"]')
  await expect(dlg).toBeVisible()
  await dlg.getByRole('button', { name: buttonText, exact: true }).click()
  await expect(dlg).toHaveCount(0)
}

async function finish(page, st, name) {
  expect(st.unknown, 'mock: unrecognised on-call routine endpoints').toEqual([])
  await page.screenshot({ path: test.info().outputPath(`${name}.png`), fullPage: true })
}

for (const vp of VIEWPORTS) {
  test.describe(`Nöbet rutini silme ve rehber — ${vp.name} (${vp.width})`, () => {
    test.use({
      viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul',
    })

    test('yönetici: Ayarlar → sil (onay) → silinme bandı, gün salt okunur → geri getir', async ({ page }) => {
      test.setTimeout(120_000)
      const del = deletionMock()
      const st = await boot(page, { del, search: '&or_view=settings' })

      const danger = page.locator('[data-slot="or-set-danger"]')
      await expect(danger).toBeVisible({ timeout: 30_000 })
      await checkLayout(page, `danger zone ${vp.name}`, PAGE)
      await danger.locator('[data-slot="or-set-delete"]').click()
      const dlg = page.locator('[data-slot="alert-dialog-content"]')
      await expect(dlg).toContainText(tx('or.del.confirmBody', OR_TEAM_NAME))
      await expect(dlg).toContainText(tx('or.del.confirmStops'))
      await expect(dlg).toContainText(tx('or.del.confirmKeeps'))
      await expect(dlg).toContainText(tx('or.del.confirmRestore'))
      await checkLayout(page, `delete confirm ${vp.name}`, '[data-slot="alert-dialog-content"]')
      await confirmDialog(page, tx('or.del.confirmButton'))
      await expect.poll(() => del.box.calls).toEqual(['delete'])

      const banner = page.locator('[data-slot="or-deleted"]')
      await expect(banner).toBeVisible({ timeout: 15_000 })
      await expect(banner).toHaveAttribute('data-can-restore', 'true')
      await expect(banner.locator('[data-slot="or-deleted-by"]')).toHaveText(tx('or.del.bannerBy', OR_SELIN.name, '25.11.2026 09:15'))
      await expect(page.locator('[data-slot="or-set-danger"]')).toHaveCount(0)   // silinmişken yok
      await checkLayout(page, `deleted banner ${vp.name}`, PAGE)

      // Gün: salt okunur (sunucu kilidi), ayrıca "salt okunur" bandı çizilmez
      await page.goto(`/?tab=oncallroutines`)
      await expect(page.locator('[data-slot="or-deleted"]')).toBeVisible({ timeout: 30_000 })
      await expect(page.locator('[data-slot="or-readonly"]')).toHaveCount(0)
      await expect(page.locator('[data-slot="or-locked"]')).toHaveCount(0)

      const daysBefore = st.requests.filter((r) => r.method === 'GET' && /\/day$/.test(r.path)).length
      await page.locator('[data-slot="or-deleted-restore"]').click()
      await expect(page.locator('[data-slot="or-deleted"]')).toHaveCount(0, { timeout: 15_000 })
      await expect(page.getByText(tx('or.del.restored')).first()).toBeVisible()
      expect(del.box.calls).toEqual(['delete', 'restore'])
      // Görünüm yeniden bağlandı → gün yeniden okundu
      await expect.poll(() => st.requests.filter((r) => r.method === 'GET' && /\/day$/.test(r.path)).length).toBeGreaterThan(daysBefore)
      expect(st.requests.filter((r) => r.method === 'POST' && r.path === `${API}/teams/${OR_TEAM_ID}/restore`)).toHaveLength(1)
      await checkLayout(page, `restored ${vp.name}`, PAGE)
      await finish(page, st, `delete-restore-${vp.name}`)
    })

    test('üye: silinme bandı yalnız bilgi; geri getir / sıfırdan başla yok', async ({ page }) => {
      test.setTimeout(90_000)
      const del = deletionMock({ initial: { at: DELETED_AT, by_name: OR_SELIN.name }, canRestore: false })
      const st = await boot(page, { del })
      const banner = page.locator('[data-slot="or-deleted"]')
      await expect(banner).toBeVisible({ timeout: 30_000 })
      await expect(banner).toHaveAttribute('data-can-restore', 'false')
      await expect(banner.locator('[data-slot="or-deleted-ask"]')).toHaveText(tx('or.del.askManager'))
      await expect(banner.locator('[data-slot="or-deleted-restore"]')).toHaveCount(0)
      await expect(banner.locator('[data-slot="or-deleted-fresh"]')).toHaveCount(0)
      await checkLayout(page, `member banner ${vp.name}`, PAGE)
      expect(del.box.calls).toEqual([])
      await finish(page, st, `member-banner-${vp.name}`)
    })

    test('sıfırdan başla: onaylı; şablon görünümüne geçer', async ({ page }) => {
      test.setTimeout(90_000)
      const del = deletionMock({ initial: { at: DELETED_AT, by_name: OR_SELIN.name } })
      const st = await boot(page, { del })
      await page.locator('[data-slot="or-deleted-fresh"]').click()
      const dlg = page.locator('[data-slot="alert-dialog-content"]')
      await expect(dlg).toContainText(tx('or.del.freshPoint1'))
      await expect(dlg).toContainText(tx('or.del.freshPoint2'))
      await checkLayout(page, `fresh confirm ${vp.name}`, '[data-slot="alert-dialog-content"]')
      await confirmDialog(page, tx('or.del.freshConfirm'))
      await expect(page.locator(PAGE)).toHaveAttribute('data-view', 'template', { timeout: 15_000 })
      await expect(page.locator('[data-slot="or-deleted"]')).toHaveCount(0)
      expect(del.box.calls).toEqual(['start-fresh'])
      await finish(page, st, `start-fresh-${vp.name}`)
    })

    test('rehber: ilk ziyarette açık, gizle → yeniden yüklemede kapalı, yeniden açılır; haftalık bölüm ve örnek sığar', async ({ page }) => {
      test.setTimeout(90_000)
      const st = await boot(page, { guideClosed: false })
      const guide = page.locator('[data-slot="or-guide"]')
      await expect(guide).toHaveAttribute('data-open', 'true')
      await expect(guide).toContainText(tx('or.guide.title'))
      await expect(guide.locator('[data-slot="or-guide-section"]')).toHaveCount(9)
      await checkLayout(page, `guide open ${vp.name}`, '[data-slot="or-guide"]')

      const weekly = guide.locator('[data-slot="or-guide-section"][data-section="weekly"] [data-slot="or-guide-trigger"]')
      await weekly.click()
      await expect(weekly).toHaveAttribute('aria-expanded', 'true')
      await expect(guide.locator('[data-slot="or-guide-example"]')).toContainText(tx('or.guide.s.weekly.exampleTitle'))
      await expect(guide).toContainText(tx('or.guide.s.weekly.2'))
      await checkLayout(page, `guide weekly ${vp.name}`, '[data-slot="or-guide"]')

      await guide.locator('[data-slot="or-guide-hide"]').click()
      await expect(guide).toHaveAttribute('data-open', 'false')
      await page.reload()
      await expect(page.locator(`${PAGE}[data-team="${OR_TEAM_ID}"]`)).toBeVisible({ timeout: 30_000 })
      await expect(page.locator('[data-slot="or-guide"]')).toHaveAttribute('data-open', 'false')
      await checkLayout(page, `guide closed ${vp.name}`, PAGE)
      await page.locator('[data-slot="or-guide-show"]').click()
      await expect(page.locator('[data-slot="or-guide"]')).toHaveAttribute('data-open', 'true')

      // Şablon düzenleyicide sıklık ipucu
      await page.goto('/?tab=oncallroutines&or_view=template')
      const hint = page.locator('[data-slot="or-tpl-freq-hint"]').first()
      await expect(hint).toBeVisible({ timeout: 30_000 })
      await checkLayout(page, `template hint ${vp.name}`, PAGE)
      await finish(page, st, `guide-${vp.name}`)
    })
  })
}
