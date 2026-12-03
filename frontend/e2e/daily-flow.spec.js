// Günlük akış (2026-12-03, D1) — gerçek tarayıcıda yerleşim + akış: bildirim kutusunun "Görevlerim" sekmesi, Panom
// "Bana düşenler" kutusu, komut paletinin yeni grupları (Ayarlar / Yönetim / alarm numarası / Kılavuz), "Kaldığınız
// yere dönün" şeridi ve alarm ayrıntısındaki "Özeti kopyala". Telefon (390, dokunmatik), tablet (768, dokunmatik),
// dizüstü (1280): taşma yok, ad / uzun metin kesilmez, dokunma hedefleri ≥ 40 px. API mock — bildirim gönderilmez.
import { test, expect } from '@playwright/test'
import { mockApi, PREFS } from './support/monitorMocks.js'
import { GATE_VIEWPORTS, expectLayout, expectInViewport, json, pageOverflow } from './support/gateChecks.js'

const HOUR = 3_600_000
const iso = (msAgo) => new Date(Date.now() - msAgo).toISOString().slice(0, 19)
const LONG_TEAM = 'Dijital Kanallar Uygulama Destek ve Nöbet Ekibi (Bireysel İnternet Bankacılığı — Canlı Ortam)'
const LONG_CHANNEL = 'Mobil Şube ve Dijital Kanallar Teknik Hata Raporu Kanalı (Kurumsal Müşteri Deneyimi)'

const TASKS = [
  { key: 'alert:9', kind: 'alert_open', level: 'CRITICAL', title: 'down.example.com', sub: 'HTTP_DOWN', at: iso(HOUR), started_at: iso(HOUR),
    tab: 'alerthistory', params: { alert: 9 }, team_id: 1, team_name: 'Takım A' },
  { key: 'approval:5:x', kind: 'approval_pending', level: 'WARNING', title: LONG_CHANNEL, sub: '2026-11', at: iso(2 * HOUR), tab: 'channelreports',
    params: { te_view: 'report', te_ch: 3, te_rep: 5 }, team_id: 1, team_name: LONG_TEAM },
  { key: 'action:7:2026-12-01', kind: 'action_overdue', level: 'HIGH', title: 'Yük dengeleyici arka uç havuzu için kapasite ve yedeklilik planı',
    sub: 'Ödeme kesintisi — 2026-11-28', at: '2026-12-01T00:00:00', tab: 'incident-history', params: { ih_view: 'actions', ih_amine: '1', ih_aover: '1' } },
  { key: 'oncall:1:x', kind: 'oncall_upcoming', level: 'INFO', title: LONG_TEAM, sub: 'override', at: iso(-3 * HOUR), started_at: iso(-3 * HOUR),
    ended_at: iso(-27 * HOUR), tab: null, params: {} },
  { key: 'fwd:12:4', kind: 'forward_received', level: 'CRITICAL', title: 'odeme-servisleri-yedek-bolge-2.cok-uzun-bir-alt-alan-adi.example.com',
    sub: 'HTTP_DOWN', at: iso(30 * 60_000), tab: null, params: {}, team_id: 2, team_name: 'Ödeme Sistemleri' },
]
const ALARM_HIT = { kind: 'alarm', id: '4812', label: 'pay.example.com', sub: '#4812', team_id: 1, tab: 'alerthistory', params: { alert: '4812' },
  team_name: null, group_name: null, tags: null, tier: null,
  meta: { alert_type: 'HTTP_DOWN', level: 'CRITICAL', resolved: false, acknowledged: true, created_at: iso(2 * HOUR) } }
const ALERT = {
  id: 4812, domain: 'odeme-servisleri-yedek-bolge-2.cok-uzun-bir-alt-alan-adi.example.com', alert_type: 'HTTP_DOWN', alert_level: 'CRITICAL',
  resolved: false, acknowledged: true, acknowledged_by: 'ayse.yilmaz', acknowledged_at: iso(HOUR), created_at: iso(2 * HOUR), team_id: 1, team_name: 'Takım A',
  message: 'HTTP 503 Service Unavailable — yük dengeleyici arka uç havuzu boş', act_scope: true, notify_scope: true,
}

/** mockApi + bu paketin uçları (sonra kaydedilen yönlendirme önce eşleşir; eşleşmeyen mockApi'ye düşer). */
async function mock(page, { prefs, inbox = TASKS } = {}) {
  const sink = { search: [] }
  await mockApi(page, { prefs })
  await page.route((u) => {
    const p = new URL(u).pathname
    return p === '/api/me/inbox' || p === '/api/search' || p.startsWith('/api/admin/alerts')
  }, async (route) => {
    const url = new URL(route.request().url())
    const p = url.pathname
    if (p === '/api/me/inbox') return route.fulfill(json({ success: true, data: inbox }))
    if (p === '/api/search') {
      const q = url.searchParams.get('q') || ''
      sink.search.push(q)
      return route.fulfill(json({ success: true, data: q.includes('4812') ? [ALARM_HIT] : [] }))
    }
    if (p === '/api/admin/alerts') {
      return route.fulfill(json({ success: true, data: [ALERT], total: 1, type_counts: { HTTP_DOWN: 1 }, level_counts: { CRITICAL: 1 },
        unacked_total: 0, stale_total: 0, stale_hours: 24, can_act: true, noc_can_write: false }))
    }
    if (p === '/api/admin/alerts/4812') return route.fulfill(json({ success: true, data: ALERT }))
    return route.fallback()
  })
  return sink
}

const bell = (page) => page.getByRole('button', { name: /^(Bildirimler|Notifications)$/ }).first()
async function settled(page, sel) {
  await page.locator(sel).evaluate((el) => Promise.all(el.getAnimations({ subtree: true }).map((a) => a.finished.catch(() => {}))))
}
const openPalette = (page) => page.evaluate(() => window.dispatchEvent(new CustomEvent('sm:palette')))

for (const vp of GATE_VIEWPORTS) {
  test.describe(`günlük akış — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('bildirim kutusu "Görevlerim": dört sekme sığar, görev satırları sarar; bağlantısız satır paneli açık bırakır', async ({ page }) => {
      test.setTimeout(90_000)
      await mock(page)
      await page.goto('/')
      await page.locator('.app-main').waitFor({ timeout: 30_000 })
      await bell(page).click()
      const panelSel = vp.width < 768 ? '[data-slot="sheet-content"]' : '[data-slot="popover-content"]'
      const panel = page.locator(panelSel)
      await expect(panel).toBeVisible()
      await settled(page, panelSel)
      const tasksTab = panel.locator('[data-slot="inbox-tab-tasks"]')
      await expect(tasksTab).toBeVisible()
      // Dört sekme panelin içinde (telefonda "Geçmiş" yalnız simge)
      for (const tab of await panel.getByRole('tab').all()) await expectInViewport(tab, vp.width, 'sekme')
      await tasksTab.click()
      const active = panel.locator('[data-slot="tabs-content"][data-state="active"]')
      await expect(active.locator('[data-inbox-row]')).toHaveCount(4)
      // Bilgi satırı nedenini söyler (iletilen alarm okuma kapsamı dışında / yaklaşan nöbet)
      await expect(active.locator('[data-inbox-row="forward_received"] [data-slot="inbox-row-info"]')).toBeVisible()
      await expect(active.locator('[data-inbox-row="oncall_upcoming"] [data-slot="inbox-row-info"]')).toBeVisible()
      await expectLayout(page, panelSel, { touch: vp.touch, label: `Görevlerim @${vp.name}` })
      // Uzun takım adı satırda tam (kesilmez)
      await expect(active.getByText(LONG_TEAM).first()).toBeVisible()

      // Bağlantısız satır (yaklaşan nöbet): tıklanınca okundu sayılır, gezinme yok, panel açık
      const before = page.url()
      const oncall = active.locator('[data-inbox-row="oncall_upcoming"]')
      await expect(oncall).toBeVisible()
      await oncall.locator('[data-inbox-open]').click()
      await page.waitForTimeout(300)
      await expect(panel).toBeVisible()
      expect(page.url()).toBe(before)

      // Bağlantılı satır (onay bekleyen kanal raporu): rapora gider, panel kapanır
      await active.locator('[data-inbox-row="approval_pending"] [data-inbox-open]').click()
      await expect(page).toHaveURL(/tab=channelreports/)
      await expect(page).toHaveURL(/te_rep=5/)
      await expect(panel).toHaveCount(0)
    })

    test('komut paleti: Ayarlar bölümü, alarm numarası ve kılavuz başlığı grupları; seçilen ayar bölümü açılır', async ({ page }) => {
      test.setTimeout(120_000)
      const sink = await mock(page)
      await page.goto('/?tab=dashboard')
      await page.locator('.app-main').waitFor({ timeout: 30_000 })
      await openPalette(page)
      const pal = page.getByRole('dialog', { name: /Hızlı arama|Quick search/ })
      await expect(pal).toBeVisible({ timeout: 30_000 })
      const box = pal.getByRole('combobox')

      // Alarm numarası (sunucu): durum rozeti ham kod değil
      await box.fill('#4812')
      const alarmRow = pal.getByRole('option').filter({ hasText: 'pay.example.com' }).first()
      await expect(alarmRow).toBeVisible({ timeout: 15_000 })
      await expect(alarmRow.locator('[data-alarm-state="acked"]')).toBeVisible()
      await expect(alarmRow).not.toContainText('HTTP_DOWN')
      expect(sink.search.some((q) => q.includes('4812'))).toBe(true)
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `palet alarm @${vp.name}` })

      // Kılavuz başlığı (istemci; kılavuz metninden)
      await box.fill('Heartbeat')
      await expect(pal.locator('[data-group="guide"]')).toBeVisible({ timeout: 15_000 })
      await expect(pal.locator('[data-group="guide"]').getByRole('option').first()).toContainText(/10\.12/)

      // Ayarlar bölümü (global yönetici: GLOBAL_ONLY SMTP de listelenir)
      await box.fill('SMTP')
      const settings = pal.locator('[data-group="settings"]')
      await expect(settings).toBeVisible({ timeout: 15_000 })
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `palet ayarlar @${vp.name}` })
      await settings.getByRole('option').first().click()
      await expect(page).toHaveURL(/tab=settings/)
      await expect(page).toHaveURL(/sec=smtp/)
      expect(await pageOverflow(page)).toBeLessThanOrEqual(1)
    })

    test('"Kaldığınız yere dönün": aynı kişi yeniden açınca şerit; tek tıkla süzgeçli sayfa', async ({ page }) => {
      test.setTimeout(90_000)
      await mock(page)
      await page.goto('/?tab=storms&sf_team=1')
      await page.locator('.app-main').waitFor({ timeout: 30_000 })
      // Oturum düşmeden hemen önceki kayıt (401 yolunun yazdığı) — bu sekmenin sessionStorage'ı
      const wrote = await page.evaluate(() => import('/src/utils/sessionResume.js').then((m) => m.rememberResume({ owner: 'demo' })))
      expect(wrote).toBe(true)
      await page.goto('/')
      const strip = page.locator('[data-slot="resume-strip"]')
      await expect(strip).toBeVisible({ timeout: 30_000 })
      await expect(strip).toHaveAttribute('data-tab', 'storms')
      await expectLayout(page, '[data-slot="resume-strip"]', { touch: vp.touch, label: `devam şeridi @${vp.name}` })
      await strip.locator('[data-action="resume-go"]').click()
      await expect(page).toHaveURL(/tab=storms/)
      await expect(page).toHaveURL(/sf_team=1/)
      await expect(strip).toHaveCount(0)
      // Tek seferlik: yeniden açılışta şerit yok
      await page.goto('/')
      await page.locator('.app-main').waitFor({ timeout: 30_000 })
      await page.waitForTimeout(500)
      await expect(page.locator('[data-slot="resume-strip"]')).toHaveCount(0)
    })

    test('alarm ayrıntısı "Özeti kopyala": düz metin ve Markdown panoya; kişi adı özete girmez', async ({ page, context, browserName }) => {
      test.setTimeout(120_000)
      if (browserName === 'chromium') await context.grantPermissions(['clipboard-read', 'clipboard-write'])
      await mock(page)
      await page.goto('/?tab=alerthistory&alert=4812')
      const detail = page.locator('[data-slot="alert-detail"][data-alert-id="4812"]')
      await expect(detail).toBeVisible({ timeout: 60_000 })
      const trigger = detail.locator('[data-slot="copy-summary"]').first()
      await expect(trigger).toBeVisible()
      await expectLayout(page, '[data-slot="alert-detail"]', { touch: vp.touch, label: `alarm ayrıntısı özet @${vp.name}` })
      await trigger.click()
      const md = page.locator('[data-format="md"]')
      await expect(md).toBeVisible()
      await expectLayout(page, '[data-slot="dropdown-menu-content"]', { touch: vp.touch, label: `özet menüsü @${vp.name}` })
      await md.click()
      await expect(page.getByText(/Markdown/).last()).toBeVisible()
      const copied = await page.evaluate(() => navigator.clipboard.readText().catch(() => null))
      if (browserName === 'chromium') expect(copied, 'panodaki özet okunabilmeli').not.toBeNull()
      if (copied != null) {
        // Bağlantı satırı (alarmın paylaşılabilir adresi) dışında ham kod yok; satırın takım adı yazılır; kişi adı yok;
        // satır başı dışındaki işaretler (`#`, `+`) ters bölüyle kaçırılmaz
        const body = copied.split('\n').filter((l) => !l.startsWith('[')).join('\n')
        expect(body).toContain('**Alarm #4812 — ')
        expect(body).toContain('odeme-servisleri-yedek-bolge-2')
        expect(body).toMatch(/- \*\*(Team|Takım):\*\* Takım A/)
        expect(copied).not.toContain('ayse.yilmaz')
        expect(body).not.toContain('HTTP_DOWN')
        expect(body).not.toContain('\\+')
      }
    })

    test('Panom "Bana düşenler": görev sayısı uyarı tonunda, satırlar sarar; bağlantısız satır tıklanmaz', async ({ page }) => {
      test.setTimeout(90_000)
      await mock(page, { prefs: { ...PREFS, dashboard: { v: 1, widgets: [{ id: 'tasks', type: 'my_tasks', size: 'lg' }] } } })
      await page.goto('/?tab=mydash')
      const widget = page.locator('[data-slot="mydash-widget"][data-type="my_tasks"]')
      await expect(widget).toBeVisible({ timeout: 30_000 })
      await expect(widget).toHaveAttribute('data-tone', 'warning')
      await expect(widget.locator('[data-slot="mydash-task"]')).toHaveCount(4)
      await expectLayout(page, '[data-slot="mydash-widget"][data-type="my_tasks"]', { touch: vp.touch, label: `Bana düşenler @${vp.name}` })
      // Satır adı tam
      await expect(widget.getByText(LONG_CHANNEL)).toBeVisible()
      // Bağlantısız satır düğme değil
      const oncallRow = widget.locator('[data-slot="mydash-task"]').filter({ hasText: LONG_TEAM }).filter({ hasNotText: LONG_CHANNEL }).first()
      await expect(oncallRow.locator('button')).toHaveCount(0)
    })

    test('Panom "Bana düşenler": iş yokken nötr (yeşil değil)', async ({ page }) => {
      test.setTimeout(60_000)
      await mock(page, { prefs: { ...PREFS, dashboard: { v: 1, widgets: [{ id: 'tasks', type: 'my_tasks', size: 'md' }] } }, inbox: [TASKS[0]] })
      await page.goto('/?tab=mydash')
      const widget = page.locator('[data-slot="mydash-widget"][data-type="my_tasks"]')
      await expect(widget).toBeVisible({ timeout: 30_000 })
      await expect(widget).toHaveAttribute('data-tone', 'muted')
      await expect(widget).not.toHaveAttribute('data-tone', 'success')
      await expectLayout(page, '[data-slot="mydash-widget"][data-type="my_tasks"]', { touch: vp.touch, label: `Bana düşenler boş @${vp.name}` })
    })
  })
}
