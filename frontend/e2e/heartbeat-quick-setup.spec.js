// Nabız İzleme H1 (2026-12-25) — hızlı kurulum, crontab'dan içe alma, reddedilen istekler, "çok kısa bitti" alanı. Gerçek
// tarayıcı; telefon (390, dokunmatik), tablet (768, dokunmatik), dizüstü (1280):
//  1) hızlı kurulum sihirbazı — ad → zamanlama (hazır seçenek) → oluştur (istek gövdesinde generate_key) → anahtar BİR KEZ
//     → ilk sinyal beklenir; taklit geçmiş ilk sinyali döndürünce "geldi" durumu ve sinyal ayrıntısı görünür; Bitti'den sonra
//     anahtar ne DOM'da ne depoda ne URL'de;
//  2) crontab'dan içe alma — yapıştırılan iki iş satırı + bir @reboot satırı; iki satır listelenir (1280'de tablo, telefon /
//     tablette kart), @reboot "atlandı" listesinde; "Oluştur" her satırı sırayla oluşturur, durumlar "tamam", sarılı crontab
//     çıktısı görünür;
//  3) reddedilen istekler — son 1 saatte reddedilen isteği olan kartta uyarı; Bağlantı sekmesinde liste, bilinmeyen kod ham
//     anahtar olarak basılmaz;
//  4) yeni izleme formunda "çok kısa bitti" alanı (varsayılan kapalı, anahtar açınca sayı alanı).
// Her aşamada: yatay taşma yok, metin kesilmez, dokunmatikte hedefler ≥ 40 px. API tamamen taklit.
import { test, expect } from '@playwright/test'
import { mockApi, MONITORS } from './support/monitorMocks.js'
import { GATE_VIEWPORTS, expectLayout, json } from './support/gateChecks.js'

const KEY = 'hbk_QuickE2e7Hs2mK9vT4rW8yZ7Kp2mQ9vT4x'
const LONG_NAME = 'Gece ERP veritabanı tam yedeği ve arşiv sunucusuna aktarım işi (Muhasebe / Finans Uygulamaları Müdürlüğü)'
const ago = (ms) => new Date(Date.now() - ms).toISOString().slice(0, 19)

const REJECTED = {
  ...MONITORS,
  heartbeat: MONITORS.heartbeat.map((m) => (m.id === 101 ? { ...m, rejections_1h: 3 } : m)),
}

async function setup(page, { monitors } = {}) {
  const sink = { creates: [], signal: false, nextId: 200 }
  await mockApi(page, monitors ? { monitors } : {})
  await page.route((u) => new URL(u).pathname === '/api/admin/teams',
    (route) => route.fulfill(json({ success: true, data: [{ id: 1, name: 'Takım A' }] })))
  await page.route((u) => new URL(u).pathname === '/api/monitoring/heartbeat', async (route) => {
    if (route.request().method() !== 'POST') return route.fallback()
    const body = JSON.parse(route.request().postData() || '{}')
    sink.creates.push(body)
    const id = sink.nextId++
    return route.fulfill({
      status: 200, contentType: 'application/json', headers: { 'Cache-Control': 'no-store' },
      body: JSON.stringify({
        success: true,
        data: {
          id, name: body.name, team_id: 1, team_name: 'Takım A', active: true, state: 'WAITING',
          ping_url: `/api/public/heartbeat/hb_e2eQuick${String(id).padStart(12, '0')}`, has_key: true, key_hint: 'vT4x',
        },
        key: KEY,
      }),
    })
  })
  await page.route((u) => /^\/api\/monitoring\/heartbeat\/\d+\/history$/.test(new URL(u).pathname), (route) => {
    const items = sink.signal
      ? [{ id: 1, signal: 'SUCCESS', received_at: ago(5_000), ok: true, run_id: 'gece-erp-yedek-2026-12-25T02:00', exit_code: 0 }]
      : []
    return route.fulfill(json({ success: true, data: { items, total: items.length } }))
  })
  await page.route((u) => /^\/api\/monitoring\/heartbeat\/\d+\/rejections$/.test(new URL(u).pathname),
    (route) => route.fulfill(json({ success: true, data: { keep: 20, items: [
      { id: 3, at: ago(60_000), reason: 'KEY_INVALID', signal: 'SUCCESS', source_ip: '10.0.0.5', user_agent: 'curl/8.5.0' },
      { id: 2, at: ago(120_000), reason: 'SOURCE_DENIED', signal: 'START', source_ip: '10.0.0.9', user_agent: 'Wget/1.21' },
      { id: 1, at: ago(180_000), reason: 'FUTURE_CODE', signal: 'FAIL' },
    ] } })))
  await page.route((u) => /^\/api\/monitoring\/heartbeat\/\d+\/timeline$/.test(new URL(u).pathname),
    (route) => route.fulfill(json({ success: true, data: { items: [] } })))
  return sink
}

const storageText = (page) => page.evaluate(() => {
  const all = []
  for (const s of [localStorage, sessionStorage]) for (let i = 0; i < s.length; i++) all.push(s.getItem(s.key(i)) || '')
  return all.join('|')
})

for (const vp of GATE_VIEWPORTS) {
  test.describe(`nabız izleme H1 — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('hızlı kurulum: ad → zamanlama → oluştur → anahtar bir kez → ilk sinyal', async ({ page }) => {
      const sink = await setup(page)
      await page.goto('/?tab=heartbeat')
      await expect(page.locator('[data-monitor-open]')).toHaveCount(7, { timeout: 20_000 })
      await page.locator('[data-slot="hbm-quick-open"]').click()
      const root = page.locator('[data-slot="hbm-quick-setup"]')
      await expect(root).toHaveAttribute('data-step', 'basics')
      await page.locator('[data-slot="hbm-qs-name"]').fill(LONG_NAME)
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} hızlı kurulum ad` })

      await page.locator('[data-slot="hbm-qs-next"]').click()
      await expect(root).toHaveAttribute('data-step', 'schedule')
      await page.locator('[data-preset="every5"] [role="radio"]').click()
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} hızlı kurulum zamanlama` })

      await page.locator('[data-slot="hbm-qs-next"]').click()
      await expect(root).toHaveAttribute('data-step', 'create')
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} hızlı kurulum özet` })

      await page.locator('[data-slot="hbm-qs-create"]').click()
      await expect(root).toHaveAttribute('data-step', 'key', { timeout: 15_000 })
      await expect(page.locator('[data-slot="hbm-qs-key-value"]')).toContainText(KEY)
      expect(sink.creates).toHaveLength(1)
      expect(sink.creates[0].generate_key).toBe(true)
      expect(sink.creates[0].name).toBe(LONG_NAME)
      expect(page.url()).not.toContain(KEY)
      expect(await storageText(page)).not.toContain(KEY)
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} hızlı kurulum anahtar` })

      await page.locator('[data-slot="hbm-qs-to-signal"]').click()
      await expect(root).toHaveAttribute('data-step', 'signal')
      const signal = page.locator('[data-slot="hbm-qs-signal"]')
      await expect(signal).toHaveAttribute('data-state', 'waiting')
      sink.signal = true
      await expect(signal).toHaveAttribute('data-state', 'found', { timeout: 15_000 })
      await expect(page.locator('[data-slot="hbm-qs-signal-detail"]')).toHaveAttribute('data-signal', 'SUCCESS')
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} hızlı kurulum ilk sinyal` })

      await page.locator('[data-slot="hbm-qs-done"]').click()
      await expect(root).toHaveCount(0)
      expect(await page.locator('body').innerText()).not.toContain(KEY)
      expect(await storageText(page)).not.toContain(KEY)
      expect(page.url()).not.toContain(KEY)
    })

    test('crontab: iki iş satırı listelenir, @reboot atlanır, oluştur her satırı yapar', async ({ page }) => {
      const sink = await setup(page)
      await page.goto('/?tab=heartbeat')
      await expect(page.locator('[data-monitor-open]')).toHaveCount(7, { timeout: 20_000 })
      await page.locator('[data-slot="monitor-csv-menu"]').click()
      await page.locator('[role="menuitem"][data-slot="hbm-crontab-import"]').click()
      const dlg = page.locator('[data-slot="hbm-crontab-import"]').last()
      await expect(dlg).toBeVisible()
      await expect(page.locator('[data-slot="hbm-ct-parse"]')).toBeDisabled()
      await page.locator('[data-slot="hbm-ct-text"]').fill([
        '# yedekler',
        '*/5 * * * * /opt/scripts/yedek-al.sh --tam',
        '0 2 * * 1-5 /usr/local/bin/gece-erp-veritabani-tam-yedegi-ve-arsiv-aktarimi.sh >> /var/log/erp-yedek.log 2>&1',
        '@reboot /opt/start.sh',
      ].join('\n'))
      await page.locator('[data-slot="hbm-ct-parse"]').click()
      await expect(page.locator('[data-slot="hbm-ct-row"]')).toHaveCount(2)
      await expect(page.locator('[data-slot="hbm-ct-skipped"] li[data-reason="REBOOT"]')).toHaveCount(1)
      await expect(page.locator('[data-slot="hbm-ct-rows"]')).toHaveAttribute('data-layout', vp.width >= 1280 ? 'table' : 'cards')
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} crontab önizleme` })

      await page.locator('[data-slot="hbm-ct-run"]').click()
      await expect(page.locator('[data-slot="hbm-ct-status"][data-status="done"]')).toHaveCount(2, { timeout: 20_000 })
      expect(sink.creates).toHaveLength(2)
      for (const body of sink.creates) expect(body.generate_key).toBe(true)
      await expect(page.locator('[data-slot="hbm-ct-output"]')).toBeVisible()
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} crontab sonuç` })
      expect(await storageText(page)).not.toContain(KEY)
      expect(page.url()).not.toContain(KEY)
    })

    test('reddedilen istekler: kartta uyarı, Bağlantı sekmesinde liste', async ({ page }) => {
      await setup(page, { monitors: REJECTED })
      await page.goto('/?tab=heartbeat')
      await expect(page.locator('[data-monitor-open]')).toHaveCount(7, { timeout: 20_000 })
      const note = page.locator('[data-slot="hbm-rejected"]')
      await expect(note).toHaveCount(1)
      await expect(note).toHaveAttribute('data-count', '3')
      await expectLayout(page, '.app-main', { touch: vp.touch, label: `${vp.name} reddedilen kart` })

      await page.goto('/?tab=heartbeat&monitor=101&mtab=connection')
      const card = page.locator('[data-slot="hbm-conn-rejections"]')
      await expect(card).toHaveAttribute('data-state', 'ok', { timeout: 20_000 })
      await expect(card.locator('[data-slot="hbm-rej-row"]')).toHaveCount(3)
      await expect(card.locator('[data-slot="hbm-rej-row"][data-reason="KEY_INVALID"]')).toBeVisible()
      await expect(card).not.toContainText('hbm.rej')
      await expect(card).not.toContainText('FUTURE_CODE')
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} reddedilen liste` })
    })

    test('yeni izleme formu: "çok kısa bitti" alanı varsayılan kapalı, anahtarla açılır', async ({ page }) => {
      await setup(page)
      await page.goto('/?tab=heartbeat')
      await expect(page.locator('[data-monitor-open]')).toHaveCount(7, { timeout: 20_000 })
      await page.getByRole('button', { name: /^(New Monitor|Yeni İzleme)$/ }).first().click()
      const field = page.locator('[data-slot="hbm-min-runtime"]')
      await field.scrollIntoViewIfNeeded()
      await expect(field).toBeVisible()
      const sw = page.locator('#hbm-min-runtime-switch')
      await expect(sw).toHaveAttribute('aria-checked', 'false')
      await sw.click()
      await expect(sw).toHaveAttribute('aria-checked', 'true')
      await expect(field.locator('input')).toHaveCount(1)
      await expectLayout(page, '[role="dialog"]', { touch: vp.touch, label: `${vp.name} çok kısa bitti` })
    })
  })
}
