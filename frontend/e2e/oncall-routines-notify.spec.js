// Nöbet Rutinleri — KİŞİYE BİLDİR (2026-12-02). Gerçek tarayıcıda 390 (dokunmatik) / 768 (dokunmatik) / 1280. Rutin uçları
// durumlu sahte sunucuyla (`support/oncallRoutineMocks.js`); bildirim uçları bu spesifikasyonun kancalarıyla (`hooks`):
//  1) Sorun kartında "Notify" → pencere: üyeler (kendisi yok), "On call" / "Managers" / "Related people" çipleri, takım dışı
//     arama ("Outside team" rozeti), hazır mesaj; gönder → alıcı başına sonuç (atlanan kişi nedeniyle, ham kod yok); kart
//     "Notified" listesini gösterir. Gövde sözleşmeyle (kaynak + kimlikler + mesaj).
//  2) Sorumlu: "Assign to me" → `@me`; kart sorumluyu gösterir; "Assigned to me" süzgeci.
//  3) Yanıtlar: açılınca okunur; yorum yazılır (gövde kırpılmış).
//  4) "Shared with me": başlıkta görülmemiş sayısı; panel açılır, satır "Mark as seen" ile işaretlenir, "Open" soruna gider.
// Her adımda (layoutAudit): sayfa yatay kaymaz, ad / uzun metin kırpılmaz, dokunmatikte hedefler ≥ 40 px. Tam sayfa görüntüsü
// EN SONDA alınır (fullPage görüntüsü Chromium'un dokunmatik öykünmesini sıfırlar).
import { test, expect } from '@playwright/test'
import { EN } from '../src/i18n/en.js'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, checkLayout } from './support/layoutAudit.js'
import {
  mockOncallRoutines, OR_TEAM_ID, OR_TEAM_NAME, OR_NOW, OR_ME, OR_AYSE, OR_MEHMET, OR_SELIN,
} from './support/oncallRoutineMocks.js'

const PAGE = '[data-slot="or-page"]'
const API = '/api/oncall-routines'
const PROBLEM_ID = 901
const DIALOG = '[role="dialog"]'
/** Takım dışı kişi — gerçek uzunlukta AD adı (sarmalı, kırpılmaz). */
const OUTSIDER = { user_id: 3320, name: 'Burak Şahinoğlu Karadeniz (Ağ Güvenliği ve Erişim Yönetimi / Kıdemli Güvenlik Mühendisi)', team_name: 'Ağ Güvenliği ve Erişim Yönetimi Takımı (Merkez)' }
const DB_CONTACT = { user_id: 3410, name: 'Elif Arslan Yücel (Veritabanı Yönetimi / Kıdemli Veritabanı Uzmanı)', active: true, deleted: false, external: true }

/** EN sözlükten metin; `{0}` `{1}` … yer tutucuları sırayla doldurulur. Anahtar yoksa test hemen düşer. */
function tx(key, ...args) {
  const s = EN[key]
  if (typeof s !== 'string') throw new Error(`EN key missing: ${key}`)
  return args.reduce((acc, a, i) => acc.split(`{${i}}`).join(String(a)), s)
}

/** Bildirim durumunu sahte sunucuya ekler. `box.shares` = gönderim gövdeleri; `box.inbox` = bana iletilenler. */
function shareMock(st) {
  const box = {
    shares: [], seen: [], comments: [
      { id: 1, problem_id: PROBLEM_ID, body: 'CDN sağlayıcısına çağrı açıldı; yanıt bekleniyor.', author_id: OR_AYSE.user_id,
        author_name: OR_AYSE.name, created_at: '2026-11-26T06:10:00Z', can_delete: false },
    ],
    inbox: [
      { id: 501, kind: 'SHARE', source: 'PROBLEM', team_id: OR_TEAM_ID, team_name: OR_TEAM_NAME, problem_id: PROBLEM_ID,
        task_id: 't-alarm', day: '2026-11-24', title: 'Ödeme ekranında gece 502 hatası', severity: 'HIGH',
        excerpt: 'Ödeme ekranında gece 02:10–02:40 arası 502 hatası; CDN kaynaklı olabilir.', message: 'Sabah ilk iş bakabilir misin?',
        sender_name: OR_SELIN.name, external: false, seen_at: null, created_at: '2026-11-26T05:30:00Z', can_open: true },
      { id: 502, kind: 'ASSIGN', source: 'PROBLEM', team_id: OR_TEAM_ID, team_name: OR_TEAM_NAME, problem_id: PROBLEM_ID,
        task_id: 't-alarm', day: '2026-11-24', title: 'Ödeme ekranında gece 502 hatası', severity: 'HIGH', excerpt: null,
        message: null, sender_name: OR_MEHMET.name, external: false, seen_at: null, created_at: '2026-11-26T05:45:00Z', can_open: true },
    ],
  }
  const pr = () => st.problems.find((p) => p.id === PROBLEM_ID)
  Object.assign(pr(), { assignee: null, comment_count: box.comments.length, notified: [], my_unseen: 0 })
  const hooks = [async ({ method, path, query, body, ok }) => {
    if (path === '/me' && method === 'GET') {
      await ok({
        generated_at: OR_NOW, badge: { count: 0, level: 'none' },
        teams: [{ team_id: OR_TEAM_ID, team_name: OR_TEAM_NAME, status: 'OPEN', required: 6, resolved: 2, overdue: 0 }],
        inbox: { unseen: box.inbox.filter((x) => !x.seen_at).length },
      })
      return true
    }
    if (path === `/teams/${OR_TEAM_ID}/share-options` && method === 'GET') {
      await ok({
        people: [{ ...OR_ME, is_me: true }, { ...OR_AYSE, is_me: false }, { ...OR_MEHMET, is_me: false }, { ...OR_SELIN, is_me: false }],
        oncall: { ...OR_AYSE },
        managers: [{ ...OR_SELIN, role: 'LEADER', external: false, is_me: false }],
        contacts: query.task_id === 't-alarm' ? [DB_CONTACT] : [],
        message_templates: ['Sabah ilk iş bakabilir misin?', 'Acil — müşteri etkisi var, lütfen hemen dönüş yap'],
        limits: { max_recipients: 20, message_max: 500 }, sent_last_hour: 4, push_enabled: true,
      })
      return true
    }
    if (path === `/teams/${OR_TEAM_ID}/share-search` && method === 'GET') {
      await ok({ items: String(query.q || '').toLowerCase().startsWith('bur') ? [OUTSIDER] : [], truncated: false })
      return true
    }
    if (path === `/teams/${OR_TEAM_ID}/shares` && method === 'POST') {
      box.shares.push(body)
      const byId = new Map([OR_AYSE, OR_MEHMET, OR_SELIN, OUTSIDER, DB_CONTACT].map((p) => [p.user_id, p]))
      const recipients = (body.user_ids || []).map((id) => {
        const p = byId.get(id) || { user_id: id, name: null }
        const skipped = id === OR_MEHMET.user_id ? 'RECENTLY_NOTIFIED' : null
        return {
          user_id: id, name: p.name, external: id === OUTSIDER.user_id || id === DB_CONTACT.user_id, skipped,
          mail: skipped ? 'skipped' : 'queued', mail_reason: null,
          push: skipped ? 'skipped' : id === OR_SELIN.user_id ? 'skipped' : 'queued', push_reason: id === OR_SELIN.user_id ? 'OPTED_OUT' : null,
        }
      })
      const sent = recipients.filter((r) => !r.skipped)
      pr().notified = sent.map((r) => ({ user_id: r.user_id, name: r.name, external: r.external, kind: 'SHARE', seen_at: null, at: OR_NOW, is_me: false }))
      await ok({ share_id: 77, source: body.source, sent: sent.length, skipped: recipients.length - sent.length, recipients })
      return true
    }
    if (path === `/problems/${PROBLEM_ID}/assignee` && method === 'PUT') {
      const p = pr()
      if (body.version !== p.version) return false
      p.version += 1
      p.assignee = body.user_id === '@me' ? { user_id: OR_ME.user_id, name: OR_ME.name, active: true, deleted: false, is_me: true } : null
      await ok({ problem: { ...p } })
      return true
    }
    if (path === `/problems/${PROBLEM_ID}/comments` && method === 'GET') {
      await ok({ items: box.comments, total: box.comments.length, max: 200, body_max: 2000, can_write: true })
      return true
    }
    if (path === `/problems/${PROBLEM_ID}/comments` && method === 'POST') {
      const c = { id: box.comments.length + 1, problem_id: PROBLEM_ID, body: body.body, author_id: OR_ME.user_id,
        author_name: OR_ME.name, created_at: OR_NOW, can_delete: true }
      box.comments.push(c)
      pr().comment_count = box.comments.length
      await ok({ comment: c })
      return true
    }
    if (path === '/inbox' && method === 'GET') {
      const items = query.status === 'unseen' ? box.inbox.filter((x) => !x.seen_at) : box.inbox
      await ok({ items, truncated: false, unseen: box.inbox.filter((x) => !x.seen_at).length, window_days: 30 })
      return true
    }
    if (path === '/shares/seen' && method === 'POST') {
      box.seen.push(body)
      const ids = new Set((body.ids || []).map(Number))
      for (const it of box.inbox) if (ids.has(it.id)) it.seen_at = OR_NOW
      await ok({ seen: ids.size, unseen: box.inbox.filter((x) => !x.seen_at).length })
      return true
    }
    return false
  }]
  return { box, hooks }
}

/** Saat sabit (İstanbul 11:41), dil İngilizce, rehber kapalı; sayfa açılır. */
async function boot(page, search = '') {
  await page.clock.setFixedTime(new Date(OR_NOW))
  await page.addInitScript(() => {
    try {
      localStorage.setItem('site-monitor-lang', 'en')
      localStorage.setItem('sm.or.guide', 'closed')
      localStorage.setItem('sm.or.guide:demo', 'closed')
    } catch { /* depolama yok */ }
  })
  await mockApi(page)
  const st = await mockOncallRoutines(page)
  const share = shareMock(st)
  st.hooks.push(...share.hooks)
  await page.goto(`/?tab=oncallroutines${search}`)
  await expect(page.locator(`${PAGE}[data-team="${OR_TEAM_ID}"]`)).toBeVisible({ timeout: 30_000 })
  return { st, box: share.box }
}

async function finish(page, st, name) {
  expect(st.unknown, 'mock: unrecognised on-call routine endpoints').toEqual([])
  await page.screenshot({ path: test.info().outputPath(`${name}.png`), fullPage: true })
}

const card = (page) => page.locator(`[data-slot="or-problem"][data-id="${PROBLEM_ID}"]`)

for (const vp of VIEWPORTS) {
  test.describe(`Nöbet rutini kişiye bildir — ${vp.name} (${vp.width})`, () => {
    test.use({
      viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch, timezoneId: 'Europe/Istanbul',
    })

    test('sorundan bildir: üyeler + çipler + takım dışı + hazır mesaj → alıcı başına sonuç; kart bildirilenleri gösterir', async ({ page }) => {
      test.setTimeout(120_000)
      const { st, box } = await boot(page)
      await expect(card(page)).toBeVisible({ timeout: 30_000 })
      await card(page).locator('[data-slot="or-problem-notify"]').click()

      const dlg = page.locator('[data-slot="or-share-dialog"]')
      await expect(dlg).toHaveAttribute('data-state', 'ok', { timeout: 15_000 })
      await expect(dlg.locator('[data-slot="or-share-members"]')).not.toContainText(OR_ME.name)   // kendisi yok
      await expect(dlg.locator('[data-slot="or-share-chip"]')).toHaveCount(3)
      await checkLayout(page, `notify dialog ${vp.name}`, DIALOG)

      await dlg.locator('[data-slot="or-share-chip"][data-chip="managers"]').click()
      await dlg.locator('[data-slot="or-share-chip"][data-chip="contacts"]').click()
      await dlg.locator('[data-slot="or-share-member"]').filter({ hasText: OR_MEHMET.name }).click()
      await dlg.locator('[data-slot="or-share-search"]').fill('bur')
      const hit = dlg.locator('[data-slot="or-share-search-hit"]').first()
      await expect(hit).toContainText(OUTSIDER.name, { timeout: 10_000 })
      await expect(hit.locator('[data-slot="or-share-external"]')).toHaveText(tx('or.share.externalBadge'))
      await hit.click()
      await expect(dlg.locator('[data-slot="or-share-count"]')).toHaveText('4/20')
      await dlg.locator('[data-slot="or-share-template"]').first().click()
      await expect(dlg.locator('[data-slot="or-share-message"]')).toHaveValue('Sabah ilk iş bakabilir misin?')
      await checkLayout(page, `notify selected ${vp.name}`, DIALOG)

      await page.locator('[data-slot="or-share-send"]').click()
      const result = page.locator('[data-slot="or-share-result"]')
      await expect(result).toBeVisible({ timeout: 15_000 })
      expect(box.shares).toEqual([{
        source: 'PROBLEM', problem_id: PROBLEM_ID, user_ids: [OR_SELIN.user_id, DB_CONTACT.user_id, OR_MEHMET.user_id, OUTSIDER.user_id],
        message: 'Sabah ilk iş bakabilir misin?',
      }])
      await expect(result).toHaveAttribute('data-sent', '3')
      const skippedRow = result.locator('[data-slot="or-share-result-row"]').filter({ hasText: OR_MEHMET.name })
      await expect(skippedRow).toContainText(tx('or.share.skippedBecause', tx('or.share.reason.RECENTLY_NOTIFIED')))
      await expect(result).not.toContainText('RECENTLY_NOTIFIED')
      await expect(result).toContainText(tx('or.share.pushSkipped', tx('or.share.reason.OPTED_OUT')))
      await checkLayout(page, `notify result ${vp.name}`, DIALOG)
      await page.locator('[data-slot="or-share-done"]').click()
      await expect(result).toHaveCount(0)

      // Kart sessizce yeniden okunur → bildirilenler listesi
      const notified = card(page).locator('[data-slot="or-problem-notified"]')
      await expect(notified).toBeVisible({ timeout: 15_000 })
      await expect(notified).toContainText(OUTSIDER.name)
      await checkLayout(page, `notified list ${vp.name}`, PAGE)
      await finish(page, st, `notify-${vp.name}`)
    })

    test('sorumlu: "Assign to me" @me gönderir; yanıtlar okunur ve yorum yazılır', async ({ page }) => {
      test.setTimeout(120_000)
      const { st, box } = await boot(page)
      await expect(card(page)).toBeVisible({ timeout: 30_000 })
      await expect(card(page).locator('[data-slot="or-problem-assignee-none"]')).toHaveText(tx('or.assign.none'))
      await card(page).locator('[data-slot="or-problem-assign-me"]').click()
      await expect(card(page).locator('[data-slot="or-problem-assignee-name"]')).toContainText(OR_ME.name, { timeout: 15_000 })
      const put = st.requests.find((r) => r.method === 'PUT' && r.path === `${API}/problems/${PROBLEM_ID}/assignee`)
      expect(put.body).toEqual({ version: 1, user_id: '@me' })
      await expect(page.locator('[data-slot="or-problems-mine"]')).toBeVisible()
      await page.locator('[data-slot="or-problems-mine"]').click()
      await expect(page.locator('[data-slot="or-problems-mine"]')).toHaveAttribute('aria-pressed', 'true')
      await expect(card(page)).toBeVisible()

      await card(page).locator('[data-slot="or-problem-comments-toggle"]').click()
      await expect(card(page).locator('[data-slot="or-problem-comment"]')).toHaveCount(1, { timeout: 15_000 })
      await card(page).locator('[data-slot="or-problem-comment-input"]').fill('  Tüketici yeniden başlatıldı, kuyruk boşaldı.  ')
      await card(page).locator('[data-slot="or-problem-comment-send"]').click()
      await expect(card(page).locator('[data-slot="or-problem-comment"]')).toHaveCount(2, { timeout: 15_000 })
      expect(box.comments.at(-1).body).toBe('Tüketici yeniden başlatıldı, kuyruk boşaldı.')
      await checkLayout(page, `assignee comments ${vp.name}`, PAGE)
      await finish(page, st, `assignee-comments-${vp.name}`)
    })

    test('düzenleme penceresi geçmiş günün notu: not salt okunur ama "Notify" var; kaynak ITEM_NOTE', async ({ page }) => {
      test.setTimeout(120_000)
      const { st, box } = await boot(page)
      const past = '2026-11-18'   // bugünden 8 gün önce — 7 günlük pencerenin dışında (TOO_OLD)
      st.items.set(`DAY:${past}:t-batch`, {
        state: 'DONE', state_by_name: OR_MEHMET.name, state_at: `${past}T06:30:00Z`, skip_reason: null, version: 3,
        note: 'Mutabakat işi 40 dk gecikti; ilgili ekibe bilgi verildi, ertesi gün izlenecek.', note_version: 2,
        note_by_name: OR_MEHMET.name, note_at: `${past}T06:31:00Z`,
      })
      await page.goto(`/?tab=oncallroutines&or_day=${past}`)
      const batch = page.locator(`[data-slot="or-task"][data-key="DAY:${past}:t-batch"]`)
      await expect(batch).toBeVisible({ timeout: 30_000 })
      await batch.locator('[data-slot="or-task-note-toggle"]').click()
      await expect(batch.locator('[data-slot="or-task-note"] textarea')).toHaveAttribute('readonly', '')
      const notify = batch.locator('[data-slot="or-task-note-notify"]')
      await expect(notify).toBeVisible()
      await checkLayout(page, `past note notify ${vp.name}`, PAGE)
      await notify.click()
      const dlg = page.locator('[data-slot="or-share-dialog"]')
      await expect(dlg).toHaveAttribute('data-state', 'ok', { timeout: 15_000 })
      await dlg.locator('[data-slot="or-share-member"]').filter({ hasText: OR_SELIN.name }).click()
      await page.locator('[data-slot="or-share-send"]').click()
      await expect(page.locator('[data-slot="or-share-result"]')).toBeVisible({ timeout: 15_000 })
      expect(box.shares).toHaveLength(1)
      expect(box.shares[0]).toMatchObject({ source: 'ITEM_NOTE', user_ids: [OR_SELIN.user_id] })
      expect(box.shares[0].item_id).toEqual(expect.any(Number))
      await page.locator('[data-slot="or-share-done"]').click()
      await finish(page, st, `past-note-${vp.name}`)
    })

    test('"Shared with me": görülmemiş sayısı; "Mark as seen" işaretler; "Open" soruna gider', async ({ page }) => {
      test.setTimeout(120_000)
      const { st, box } = await boot(page)
      const btn = page.locator('[data-slot="or-inbox-open-btn"]')
      await expect(btn.locator('[data-slot="or-inbox-unseen"]')).toHaveText('2', { timeout: 30_000 })
      await btn.click()
      const body = page.locator('[data-slot="or-inbox-body"]')
      await expect(body).toHaveAttribute('data-phase', 'ok', { timeout: 15_000 })
      await expect(body.locator('[data-slot="or-inbox-item"]')).toHaveCount(2)
      await expect(body.locator('[data-slot="or-inbox-message"]')).toHaveText('Sabah ilk iş bakabilir misin?')
      await checkLayout(page, `inbox ${vp.name}`, '[data-slot="sheet-content"]')

      await body.locator('[data-slot="or-inbox-item"][data-id="502"] [data-slot="or-inbox-seen"]').click()
      await expect(body.locator('[data-slot="or-inbox-item"]')).toHaveCount(1, { timeout: 15_000 })
      expect(box.seen).toEqual([{ ids: [502] }])

      await body.locator('[data-slot="or-inbox-item"][data-id="501"] [data-slot="or-inbox-open"]').click()
      await expect(page).toHaveURL(/[?&]or_problem=901(&|$)/, { timeout: 15_000 })
      await expect.poll(() => box.seen.length).toBe(2)
      await expect(page.locator(`[data-slot="or-day"]`)).toBeVisible({ timeout: 15_000 })
      await finish(page, st, `inbox-${vp.name}`)
    })
  })
}
