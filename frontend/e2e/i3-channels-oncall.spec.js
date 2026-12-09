// İ3 — Kanallar ve nöbet (2026-12-03). Gerçek uygulama rotaları, API mock'lu (yalnız /api/). Telefon (390, dokunmatik),
// tablet (768, dokunmatik) ve dizüstünde (1280):
//   - Etkinliklerim "Nöbetlerim" kartı: yalnız kişinin kendi dilimleri (uzun takım adı sarılır), .ics indirmesi (gerçek
//     dosya: VCALENDAR, UTC "Z" zamanları, başka kişi / telefon yok), hatırlatma tercihi yalnız değişen alanlarla PUT;
//   - Bildirim grubu Teams / Slack kanalı (§9): adres yazılır ama hiç gösterilmez; kayıtlı kanal tür + ana makine; gövdede
//     yalnız değişen kanal anahtarları; Workflows önerisi tek dokunuşla türü değiştirir (adres yeniden yazılmadan);
//   - Takım çalışma kılavuzları (§13): satır menüsünden pencere, aile satırları, yaz → kaydet (sürümle PUT);
//   - HTTP API doğrulama kuralları (§15): gelişmiş istekte kural kipine geçiş, kural ekleme, pencere sığar.
// Her adımda ortak yerleşim kapısı (taşma yok, ad kesilmez, dokunmatikte ≥ 40 px).
import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { VIEWPORTS, json, pathIs, checkLayout, settle } from './support/layoutAudit.js'

const LONG_TEAM = 'Dijital Kanallar Mobil Bankacılık ve Uzun Adlı Uygulama Geliştirme Ekibi (Nöbet)'
const LONG_GROUP = 'Gece Vardiyası Nöbetçi Operasyon ve Ödeme Altyapısı Uyarı Alıcıları Grubu'
const WF_URL = 'https://prod-12.westeurope.logic.azure.com:443/workflows/0a1b2c3d4e5f/triggers/manual/paths/invoke?api-version=2016-06-01&sp=%2Ftriggers%2Fmanual%2Frun&sig=GIZLI-IMZA-DEGERI'
const HOUR = 3_600_000
const isoZ = (ms) => new Date(ms).toISOString().slice(0, 19) + 'Z'

async function base(page) {
  await mockApi(page, { role: 'ADMIN', globalAdmin: true })
}

for (const vp of VIEWPORTS) {
  test.describe(`İ3 kanallar ve nöbet — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('Nöbetlerim: kendi dilimleri, .ics indirmesi, hatırlatma yalnız değişen alanlarla', async ({ page }) => {
      test.setTimeout(90_000)
      await base(page)
      const puts = []
      const now = Date.now()
      const slots = [
        { team_id: 1, team_name: LONG_TEAM, starts_at: isoZ(now - 2 * HOUR), ends_at: isoZ(now + 22 * HOUR), override: false, in_progress: true },
        { team_id: 1, team_name: LONG_TEAM, starts_at: isoZ(now + 7 * 24 * HOUR), ends_at: isoZ(now + 8 * 24 * HOUR), override: true, in_progress: false },
      ]
      let reminder = { enabled: false, minutes_before: 60, push: true, mail: false }
      await page.route(pathIs('/api/me/oncall'), (route) => json({ success: true, data: {
        days: 60, from: isoZ(now), slots, truncated: false, reminder, reminder_minutes: [15, 30, 60, 120, 240, 480] } })(route))
      await page.route(pathIs('/api/me/oncall/reminder'), (route) => {
        const b = JSON.parse(route.request().postData() || '{}')
        puts.push(b)
        reminder = { ...reminder, ...b }
        return json({ success: true, changed: true, data: reminder })(route)
      })
      await page.goto('/?tab=myactivity')
      const card = page.locator('[data-slot="my-oncall"][data-state="ready"]')
      await expect(card).toBeVisible({ timeout: 20_000 })
      await expect(card.locator('[data-slot="my-oncall-slot"]')).toHaveCount(2)
      await expect(card.locator('[data-slot="my-oncall-slot"][data-in-progress="true"]')).toHaveCount(1)
      await expect(card).toContainText(LONG_TEAM)
      await card.scrollIntoViewIfNeeded()
      await checkLayout(page, `Nöbetlerim @${vp.name}`, '[data-slot="my-oncall"]')

      const [dl] = await Promise.all([page.waitForEvent('download'), card.locator('[data-slot="my-oncall-ics"]').click()])
      expect(dl.suggestedFilename()).toMatch(/^site-monitor-nobetlerim-\d{8}\.ics$/)
      const ics = await (await import('node:fs/promises')).readFile(await dl.path(), 'utf8')
      expect(ics.startsWith('BEGIN:VCALENDAR\r\n')).toBe(true)
      expect((ics.match(/BEGIN:VEVENT/g) || []).length).toBe(2)
      expect(ics).toMatch(/DTSTART:\d{8}T\d{6}Z/)
      expect(ics).not.toMatch(/TEL|MAILTO|@example/i)

      // Hatırlatma: aç + 30 dk + e-posta → yalnız değişen üç alan
      await card.locator('[data-slot="my-oncall-reminder"] [role="switch"]').click()
      await card.locator('[data-slot="my-oncall-reminder"] select').selectOption('30')
      await card.locator('[data-slot="my-oncall-rem-mail"] [role="checkbox"]').click()
      await card.locator('[data-slot="my-oncall-rem-save"]').click()
      await expect.poll(() => puts.length).toBe(1)
      expect(puts[0]).toEqual({ enabled: true, minutes_before: 30, mail: true })
      await expect(card.locator('[data-slot="my-oncall-rem-save"]')).toBeDisabled()
      await checkLayout(page, `Nöbetlerim hatırlatma @${vp.name}`, '[data-slot="my-oncall"]')
    })

    test('bildirim grubu kanalı: adres yazılır ama gösterilmez; yalnız değişen kanal alanı gider; Workflows önerisi', async ({ page }) => {
      test.setTimeout(120_000)
      await base(page)
      const puts = []
      const groups = [
        { id: 21, team_id: 1, name: LONG_GROUP, emails: ['nobet@example.com'], inactive_emails: [], is_default: true, active: true, can_write: true,
          has_webhook: false, webhook_type: null, webhook_host: null },
        { id: 22, team_id: 1, name: 'Ödeme Alarm Alıcıları', emails: ['odeme@example.com'], inactive_emails: [], is_default: false, active: true, can_write: true,
          has_webhook: true, webhook_type: 'TEAMS', webhook_host: 'prod-12.westeurope.logic.azure.com' },
      ]
      await page.route(pathIs('/api/admin/teams'), json({ success: true, data: [{ id: 1, name: LONG_TEAM, active: true, email: 'dijital@example.com' }] }))
      await page.route(pathIs('/api/notification-groups'), json({ success: true, data: { groups, writable_team_ids: ['1'], team_emails: { 1: 'dijital@example.com' } } }))
      await page.route(pathIs('/api/notification-groups/usage-counts'), json({ success: true, data: { counts: {}, stamped_open_alerts: {} } }))
      await page.route((u) => /^\/api\/notification-groups\/\d+$/.test(new URL(u).pathname), (route) => {
        if (route.request().method() !== 'PUT') return route.fallback()
        const id = Number(new URL(route.request().url()).pathname.split('/').pop())
        const b = JSON.parse(route.request().postData() || '{}')
        puts.push([id, b])
        return json({ success: true, data: { ...groups.find((g) => g.id === id) } })(route)
      })
      await page.goto('/?tab=admin&g_tab=notifyGroups')
      const row = (id) => page.locator(`[data-group-id="${id}"]`).first()
      await expect(row(22)).toBeVisible({ timeout: 20_000 })
      await expect(row(22).locator('[data-slot="ng-webhook-badge"]')).toHaveAttribute('data-type', 'TEAMS')
      await expect(row(21).locator('[data-slot="ng-webhook-badge"]')).toHaveCount(0)

      // 1) Kanalsız grup: adres yaz → yalnız webhook_url
      await row(21).getByRole('button', { name: /Actions/ }).click()
      await page.getByRole('menuitem', { name: /^Edit$/ }).click()
      const dlg = page.getByRole('dialog').last()
      const sec = dlg.locator('[data-slot="ng-webhook"]')
      await expect(sec).toBeVisible()
      await sec.locator('[data-slot="ng-webhook-url"]').fill('http://hooks.slack.com/x')
      await expect(sec.locator('[data-slot="ng-webhook-url"]')).toHaveAttribute('aria-invalid', 'true')
      await expect(dlg.getByRole('button', { name: /^Save$/ })).toBeDisabled()
      await sec.locator('[data-slot="ng-webhook-url"]').fill(WF_URL)
      await sec.scrollIntoViewIfNeeded()
      await checkLayout(page, `grup formu kanal @${vp.name}`, '[role="dialog"]')
      await dlg.getByRole('button', { name: /^Save$/ }).click()
      await expect.poll(() => puts.length).toBe(1)
      expect(puts[0]).toEqual([21, { webhook_url: WF_URL }])
      await expect(page.getByRole('dialog')).toHaveCount(0)

      // 2) Kayıtlı kanal (Teams türü, Workflows ana makinesi): adres GÖSTERİLMEZ; öneri → yalnız webhook_type
      await row(22).getByRole('button', { name: /Actions/ }).click()
      await page.getByRole('menuitem', { name: /^Edit$/ }).click()
      const dlg2 = page.getByRole('dialog').last()
      const sec2 = dlg2.locator('[data-slot="ng-webhook"]')
      await expect(sec2.locator('[data-slot="ng-webhook-saved"]')).toContainText('prod-12.westeurope.logic.azure.com')
      await expect(sec2.locator('[data-slot="ng-webhook-url"]')).toHaveValue('')
      expect(await dlg2.textContent()).not.toContain('/workflows/')
      const hint = sec2.locator('[data-slot="ng-webhook-workflow-hint"]')
      await expect(hint).toBeVisible()
      await sec2.scrollIntoViewIfNeeded()
      await checkLayout(page, `grup formu kayıtlı kanal @${vp.name}`, '[role="dialog"]')
      await hint.getByRole('button').click()
      await expect(hint).toHaveCount(0)
      await dlg2.getByRole('button', { name: /^Save$/ }).click()
      await expect.poll(() => puts.length).toBe(2)
      expect(puts[1]).toEqual([22, { webhook_type: 'TEAMS_WORKFLOW' }])
    })

    test('takım çalışma kılavuzları: satır menüsü → pencere → yaz → kaydet', async ({ page }) => {
      test.setTimeout(90_000)
      await base(page)
      const puts = []
      await page.route(pathIs('/api/admin/teams'), json({ success: true, data: [{ id: 1, name: LONG_TEAM, active: true, email: 'dijital@example.com' }] }))
      await page.route(pathIs('/api/teams/1/guides'), json({ success: true, data: {
        team_id: 1, families: ['http', 'keyword', 'page', 'pagespeed', 'ping', 'port', 'dns', 'domain', 'scripted', 'dbquery', 'heartbeat', 'cert'],
        max_chars: 20000, can_edit: true,
        guides: [{ family: 'ping', guide: '1. Ağ ekibini arayın\n2. Yedek hattı kontrol edin', version: 2, updated_by: 'demo', updated_at: '2026-12-01T09:00:00Z' }],
      } }))
      await page.route((u) => /^\/api\/teams\/1\/guides\/[a-z]+$/.test(new URL(u).pathname), (route) => {
        puts.push([new URL(route.request().url()).pathname, JSON.parse(route.request().postData() || '{}')])
        return json({ success: true, changed: true, data: { family: 'http', version: 1 } })(route)
      })
      await page.goto('/?tab=admin&g_tab=teams')
      const trigger = page.locator('[data-slot="team-manager"] button[data-kebab="labeled"]').first()
      await expect(trigger).toBeVisible({ timeout: 20_000 })
      await trigger.click()
      await page.getByRole('menuitem', { name: /Runbook guides/ }).click()
      const dlg = page.locator('[data-slot="tguide-dialog"]')
      await expect(dlg.locator('[data-slot="tguide-row"]')).toHaveCount(12)
      await expect(dlg.locator('[data-slot="tguide-row"][data-family="ping"]')).toHaveAttribute('data-has', 'true')
      await settle(page)
      await checkLayout(page, `kılavuz penceresi @${vp.name}`, '[role="dialog"]')
      const http = dlg.locator('[data-slot="tguide-row"][data-family="http"]')
      await http.getByRole('button', { name: /^Edit the .* guide$/ }).click()
      const editor = http.locator('[data-slot="tguide-editor"]')
      await expect(editor).toBeVisible()
      await editor.locator('textarea').fill('Önce yük dengeleyiciyi kontrol edin')
      await checkLayout(page, `kılavuz düzenleyici @${vp.name}`, '[role="dialog"]')
      await editor.locator('[data-slot="tguide-save"]').click()
      await expect.poll(() => puts.length).toBe(1)
      expect(puts[0][0]).toBe('/api/teams/1/guides/http')
      expect(puts[0][1]).toMatchObject({ guide: 'Önce yük dengeleyiciyi kontrol edin', version: 0 })
    })

    test('elle yeniden gönderim: grup kanalı satırı (adres yok) çıkarılınca gövdede excludeChannels', async ({ page }) => {
      test.setTimeout(90_000)
      await base(page)
      const alert = { id: 501, domain: 'odeme-servisleri-yedek-bolge-2.cok-uzun-bir-alt-alan-adi.example.com', alert_type: 'HTTP_DOWN',
        alert_level: 'CRITICAL', resolved: false, acknowledged: false, created_at: new Date(Date.now() - 600_000).toISOString().slice(0, 19),
        team_id: 1, team_name: LONG_TEAM, message: 'HTTP 503' }
      const posts = []
      await page.route(pathIs('/api/admin/alerts/501'), json({ success: true, data: alert }))
      await page.route(pathIs('/api/admin/alerts/501/notifications'), json({ success: true, data: [] }))
      await page.route(pathIs('/api/admin/alerts/501/re-notify/preview'), json({ success: true, data: {
        alert_id: 501,
        recipients: [{ email: 'takim-a@example.com', name: LONG_TEAM, role: 'Takım maili', kind: 'TEAM' }],
        channels: [{ group_id: 22, group_name: LONG_GROUP, type: 'TEAMS_WORKFLOW', host: 'prod-12.westeurope.logic.azure.com' }],
        webhook: { channel_enabled: true, block_reason: null, recipients: [] },
      } }))
      await page.route(pathIs('/api/admin/alerts/501/re-notify'), (route) => {
        if (route.request().method() !== 'POST') return route.fallback()
        posts.push(JSON.parse(route.request().postData() || '{}'))
        return json({ success: true, data: { status: 'queued', recipients_queued: 1 } })(route)
      })
      await page.goto('/?tab=alerthistory&alert=501')
      const body = page.locator('[data-slot="alert-detail-body"]')
      await expect(body).toBeVisible({ timeout: 20_000 })
      await body.getByRole('button', { name: /^Re-Notify$/ }).click()
      const modal = page.getByRole('dialog', { name: 'Re-notify — confirm recipients' })
      await expect(modal).toBeVisible()
      const ch = modal.locator('[data-slot="renotify-channels"]')
      await expect(ch).toContainText(LONG_GROUP)
      await expect(ch.locator('[data-slot="renotify-channel-host"]')).toHaveText('prod-12.westeurope.logic.azure.com')
      // Kanal adresi hiçbir yerde yok — yalnız grup, tür, ana makine
      expect(await modal.textContent()).not.toContain('/workflows/')
      await expect(modal).toContainText('2 recipients selected (1 e-mail, 0 webhook, 1 channel)')
      await settle(page)
      await checkLayout(page, `yeniden gönderim kanal satırı @${vp.name}`, '[role="dialog"]')
      await ch.getByRole('checkbox').click()
      await expect(modal).toContainText('1 recipients selected (1 e-mail, 0 webhook, 0 channel)')
      await modal.getByRole('button', { name: /^Send$/ }).click()
      await expect.poll(() => posts.length).toBe(1)
      expect(posts[0].excludeChannels).toEqual([22])
    })

    test('HTTP API doğrulama kuralları: kural kipine geçiş, kural ekleme, pencere sığar', async ({ page }) => {
      test.setTimeout(90_000)
      await base(page)
      await page.goto('/?tab=http')
      await page.getByRole('button', { name: /^(Yeni Monitör|New Monitor)$/ }).first().click({ timeout: 20_000 })
      const adv = page.locator('[data-slot="http-advanced"]')
      await adv.waitFor()
      const trig = adv.getByRole('button', { name: /Advanced request/ })
      if ((await trig.getAttribute('aria-expanded')) !== 'true') await trig.click()
      await adv.locator('[data-slot="http-rules-switch"]').click()
      const rules = adv.locator('[data-slot="http-rules"][data-mode="rules"]')
      await expect(rules).toBeVisible()
      await expect(rules.locator('[data-slot="http-rule"]')).toHaveCount(1)
      await rules.locator('[data-slot="http-rules-add"]').click()
      await expect(rules.locator('[data-slot="http-rule"]')).toHaveCount(2)
      await expect(rules.locator('[data-slot="http-rule"]').nth(1)).toHaveAttribute('data-kind', 'HEADER')
      await rules.scrollIntoViewIfNeeded()
      await checkLayout(page, `HTTP kuralları @${vp.name}`, '[role="dialog"]')
    })
  })
}
