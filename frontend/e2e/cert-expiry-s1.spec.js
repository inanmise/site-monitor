// S1 "Bitişi kaçırmama" (2026-12-03) — yeni arayüz öğeleri gerçek tarayıcıda, telefon (390, dokunmatik), tablet (768,
// dokunmatik), dizüstü (1280):
//   - madde 1: ulaşılamayan uçta SON GÖRÜLEN sertifika — Sertifika Panosu kartı (`cert-last-known`), Uyarılar gerekçe
//     çipi (`attn-reason` lastKnown + görüldüğü gün), Yenileme Önerileri UNREACHABLE metni;
//   - madde 2: kontrol sıklığı saatliğe indi — kartta neden (`cert-interval-tightened`);
//   - madde 3: kayıt alanı kapsaması kartı (Alan Adı sayfası + Envanter) — özet, satırlar, tek oluşturma mevcut
//     `POST /api/monitoring/domain` ucuyla (gövde ölçülür), okuma hatası "her şey izleniyor" değil;
//   - madde 10: "Bugün başlaması gereken" kutucuğu + "En geç … başlayın" satırı.
// Her yerde: yatay taşma yok, metin kesilmez, dokunmatikte hedefler ≥ 40 px (`gateChecks.expectLayout`).
// Ekran görüntüleri `S1_SHOTS` klasörüne (verilmezse test-results).
import { test, expect } from '@playwright/test'
import { mockApi, RENEWAL_ADVICE } from './support/monitorMocks.js'
import { CERTS, CERT_DOMAINS, PERMS, mockCertApi } from './support/certMocks.js'
import { GATE_VIEWPORTS, expectLayout, expectInViewport, json } from './support/gateChecks.js'

const SHOTS = process.env.S1_SHOTS || 'test-results'
const DAY = 86_400_000
const iso = (msAgo) => new Date(Date.now() - msAgo).toISOString().slice(0, 19)
const inDays = (d) => new Date(Date.now() + d * DAY).toISOString().slice(0, 19)
/** İstanbul günü (UTC+3, yaz saati yok) 'yyyy-MM-dd' — sunucunun `renew_by` biçimi. */
const istanbulDay = (offsetDays = 0) => new Date(Date.now() + 3 * 3_600_000 + offsetDays * DAY).toISOString().slice(0, 10)
const LONG_TEAM = 'Ödeme Kanalları ve Dijital Hizmetler Platform Ekibi (Uzun Bölüm Adı / Birim)'

/** Ulaşılamayan uç: son görülen sertifika 5 gün sonra bitiyor, 3 gün önce görüldü; aralık hatadan dolayı saatlik. */
const DOWN_ROW = {
  ...CERTS.find((c) => c.domain === CERT_DOMAINS.down),
  status: 'error', error: 'Connection timeout after 10s',
  last_known_not_after: inDays(5), last_known_days: 5, last_known_seen_at: iso(3 * DAY),
  interval_tightened: 'error', check_interval_hours: 24,
}
const CERTS_S1 = CERTS.map((c) => (c.domain === CERT_DOMAINS.down ? DOWN_ROW : c))

async function mockS1(page) {
  await mockApi(page, { perms: PERMS })
  await mockCertApi(page)
  await page.route((u) => new URL(u).pathname === '/api/certificates', (route) =>
    route.fulfill(json({ success: true, data: CERTS_S1, timestamp: iso(0) })))
  await page.route((u) => new URL(u).pathname === '/api/warnings', (route) =>
    route.fulfill(json({ success: true, data: [DOWN_ROW], timestamp: iso(0) })))
}

for (const vp of GATE_VIEWPORTS) {
  test.describe(`S1 bitişi kaçırmama — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('madde 1 + 2: kartta son görülen sertifika ve sıklaştırma nedeni; Uyarılar çipi görüldüğü günü yazar', async ({ page }) => {
      test.setTimeout(150_000)
      await mockS1(page)
      await page.goto('/?tab=dashboard')
      const card = page.locator('[data-slot="cert-grid"] [data-slot="card"]').filter({ hasText: CERT_DOMAINS.down })
      await expect(card).toHaveCount(1, { timeout: 60_000 })
      await card.scrollIntoViewIfNeeded()
      const lk = card.locator('[data-slot="cert-last-known"]')
      await expect(lk).toBeVisible()
      await expect(lk).toHaveAttribute('data-days', '5')
      await expect(lk).toContainText('Last seen certificate: 5 days left')
      await expect(lk).toContainText('seen on')
      const tight = card.locator('[data-slot="cert-interval-tightened"]')
      await expect(tight).toHaveAttribute('data-reason', 'error')
      await expect(tight).toContainText('Checked hourly because the last check failed.')
      // Bayat bilgi asla yeşil değil: 5 gün → yıkıcı ton
      expect(await lk.getAttribute('class')).toMatch(/destructive/)
      await expectInViewport(card, vp.width, 'kart')
      await expectLayout(page, '[data-slot="cert-last-known"], [data-slot="cert-interval-tightened"]', { touch: vp.touch, label: 'kart notları' })
      await card.screenshot({ path: `${SHOTS}/s1-card-${vp.name}.png` })

      // Uyarılar: lastKnown çipi + "seen on <gün>"
      await page.goto('/?tab=warnings')
      const chip = page.locator('[data-slot="attn-reason"][data-reason="lastKnown"]').first()
      await expect(chip).toBeVisible({ timeout: 60_000 })
      await expect(chip).toContainText('Last seen certificate expires in 5 days')
      await expect(chip).toContainText('seen on')
      await chip.scrollIntoViewIfNeeded()
      await expectLayout(page, '[data-slot="attn-reasons"]', { touch: vp.touch, label: 'uyarı çipleri' })
      await page.screenshot({ path: `${SHOTS}/s1-warnings-${vp.name}.png` })
    })

    test('madde 10 + 1: "Bugün başlaması gereken" kutucuğu süzer, satırda en geç başlama günü; ulaşılamayan satırda son görülen', async ({ page }) => {
      test.setTimeout(150_000)
      const rows = RENEWAL_ADVICE.map((a) => {
        if (a.domain === 'auth.example.com') return { ...a, renew_by: istanbulDay(0), window_days: 74 }
        if (a.domain === 'mail.example.com') return { ...a, renew_by: istanbulDay(-2) }
        if (a.domain === 'm.example.com') return { ...a, renew_by: istanbulDay(9) }
        if (a.code === 'UNREACHABLE') return { ...a, last_known_days: 4, last_known_not_after: inDays(4), last_known_seen_at: iso(2 * DAY) }
        return a
      })
      await mockApi(page, { perms: { 'inventory.list': { view: true }, 'inventory.crud': { view: true, edit: true } } })
      await page.route((u) => new URL(u).pathname === '/api/renewal-advice', (route) =>
        route.fulfill(json({ success: true, data: rows, count: rows.length, timestamp: new Date().toISOString() })))
      await page.goto('/?tab=renewal')
      await expect(page.locator('[data-slot="rn-list"]')).toBeVisible({ timeout: 60_000 })

      const tile = page.locator('[data-slot="stat-item"][data-key="startToday"]')
      await expect(tile).toBeVisible()
      await expect(tile.locator('[data-slot="stat-value"]')).toHaveText('2')

      const card = (d) => page.locator('[data-slot="renewal-card"]')
        .filter({ has: page.locator('[data-slot="rn-domain"]', { hasText: new RegExp(`^${d.replace(/\./g, '\\.')}$`) }) })
      await expect(card('auth.example.com').locator('[data-slot="rn-start-by"]')).toHaveAttribute('data-state', 'today')
      await expect(card('mail.example.com').locator('[data-slot="rn-start-by"]')).toHaveAttribute('data-state', 'late')
      await expect(card('m.example.com').locator('[data-slot="rn-start-by"]')).toHaveAttribute('data-state', 'by')
      await expect(card('m.example.com').locator('[data-slot="rn-start-by"]')).toContainText('Start by')
      // renew_by olmayan satırda satır yok (eski davranış)
      await expect(card('docs.example.org').locator('[data-slot="rn-start-by"]')).toHaveCount(0)
      // Ulaşılamayan uç: son görülen sertifikanın günü metne girer
      await expect(card('vpn.example.net')).toContainText('The last seen certificate expires in 4 days (seen on')

      await tile.click()
      await expect(tile).toHaveAttribute('aria-pressed', 'true')
      await expect(page.locator('[data-slot="renewal-card"]')).toHaveCount(2)
      await expectLayout(page, '[data-slot="rn-list"], [data-slot="stats-panel"]', { touch: vp.touch, label: 'öneriler' })
      await page.screenshot({ path: `${SHOTS}/s1-renewal-${vp.name}.png`, fullPage: true })
    })

    test('madde 3: Alan Adı sayfasında kayıt alanı kapsaması — özet, satırlar, tek oluşturma mevcut uçla', async ({ page }) => {
      test.setTimeout(150_000)
      const creates = []
      await mockApi(page)
      await page.route((u) => new URL(u).pathname === '/api/noc/groups/options', (route) =>
        route.fulfill(json({ success: true, data: { groups: [], disabled_types: [], has_active_group: false } })))
      await page.route((u) => new URL(u).pathname === '/api/inventory/registrable-coverage', (route) => route.fulfill(json({
        success: true,
        data: {
          summary: { total: 3, monitored: 1, monitored_other: 0, paused: 1, unmonitored: 2, nearest_unmonitored_days: 23,
            nearest_unmonitored: 'ornek-kurum-hizmetleri.com.tr', unknown_expiry: 1, unresolvable_hosts: 0 },
          items: [
            { registrable: 'ornek-kurum-hizmetleri.com.tr', state: 'none', expiry: inDays(23), days: 23, registrar: 'Registrar A',
              expiry_checked_at: iso(DAY), host_count: 5,
              hosts: [{ id: 1, domain: 'app.ornek-kurum-hizmetleri.com.tr', team_id: 1 }, { id: 2, domain: 'odeme-servisleri-yedek-bolge.ornek-kurum-hizmetleri.com.tr', team_id: 1 },
                { id: 3, domain: 'api.ornek-kurum-hizmetleri.com.tr', team_id: 2 }],
              teams: [{ id: 1, name: LONG_TEAM, role: 'SY' }, { id: 2, name: 'Takım B', role: 'UG' }],
              create_team_ids: [1, 2], can_create: true, default_group: 'Kurumsal Web' },
            { registrable: 'example.net', state: 'paused', expiry: null, days: null, registrar: null, expiry_checked_at: null, host_count: 1,
              hosts: [{ id: 4, domain: 'cdn.example.net', team_id: 1 }], teams: [{ id: 1, name: LONG_TEAM, role: 'SY' }],
              // Eski sunucu duraklatılmış satırda da can_create gönderebilir — istemci yine "oluştur" önermez (S1 inceleme L8)
              create_team_ids: [1], can_create: true, default_group: null, monitor: { id: 8, name: 'example.net', active: false } },
            { registrable: 'example.com', state: 'monitored', expiry: inDays(300), days: 300, registrar: 'Registrar B', host_count: 2,
              hosts: [{ id: 5, domain: 'www.example.com', team_id: 1 }], teams: [{ id: 1, name: 'Takım A', role: 'SY' }],
              create_team_ids: [1], can_create: false, default_group: null, monitor: { id: 9, name: 'example.com', active: true } },
          ],
          truncated: false,
        },
      })))
      await page.route((u) => new URL(u).pathname === '/api/monitoring/domain', async (route) => {
        if (route.request().method() !== 'POST') return route.fallback()
        creates.push(JSON.parse(route.request().postData() || '{}'))
        return route.fulfill(json({ success: true, data: { id: 501, name: 'ornek-kurum-hizmetleri.com.tr' } }))
      })
      await page.goto('/?tab=domain')
      const cov = page.locator('[data-slot="reg-coverage"]')
      await expect(cov).toHaveAttribute('data-state', 'ok', { timeout: 60_000 })
      await expect(cov).toHaveAttribute('data-tone', 'bad')
      await expect(cov.locator('[data-slot="reg-coverage-summary"]')).toContainText('23')
      await cov.locator('[data-slot="reg-coverage-toggle"]').click()
      const row = cov.locator('[data-slot="reg-coverage-row"][data-registrable="ornek-kurum-hizmetleri.com.tr"]')
      await expect(row).toBeVisible()
      await expect(row).toHaveAttribute('data-state', 'none')
      // Varsayılan yalnız izlenmeyenler (none + paused): izlenen satır gizli
      await expect(cov.locator('[data-slot="reg-coverage-row"]')).toHaveCount(2)
      await expect(row).toContainText(LONG_TEAM)
      // Tek uç: tekil metin ("1 endpoints" değil)
      const paused = cov.locator('[data-slot="reg-coverage-row"][data-registrable="example.net"]')
      await expect(paused).toContainText('1 endpoint: cdn.example.net')
      // Duraklatılmış izleme: oluşturma / seçim yok, "duraklatılmış izleme var" + izlemeyi aç (S1 inceleme L8)
      await expect(paused.locator('[data-slot="reg-coverage-create"]')).toHaveCount(0)
      await expect(paused.locator('[data-slot="reg-coverage-select"]')).toHaveCount(0)
      await expect(paused.locator('[data-slot="reg-coverage-paused-exists"]')).toBeVisible()
      await expect(paused.locator('[data-slot="reg-coverage-open"]')).toBeVisible()
      await expectLayout(page, '[data-slot="reg-coverage"]', { touch: vp.touch, label: 'kapsama kartı' })
      await expectInViewport(cov, vp.width, 'kapsama kartı')
      await cov.screenshot({ path: `${SHOTS}/s1-coverage-${vp.name}.png` })

      await row.locator('[data-slot="reg-coverage-create"]').click()
      const dlg = page.locator('[data-slot="reg-create-dialog"]')
      await expect(dlg).toBeVisible()
      await expect(dlg.locator('[data-slot="reg-create-group"]')).toHaveValue('Kurumsal Web')
      await expectLayout(page, '[data-slot="reg-create-dialog"], [data-slot="reg-create-footer"]', { touch: vp.touch, label: 'oluşturma penceresi' })
      await page.screenshot({ path: `${SHOTS}/s1-create-${vp.name}.png` })
      await page.locator('[data-slot="reg-create-submit"]').click()
      await expect.poll(() => creates.length, { timeout: 15_000 }).toBe(1)
      expect(creates[0]).toMatchObject({ name: 'ornek-kurum-hizmetleri.com.tr', domain: 'ornek-kurum-hizmetleri.com.tr', teamId: 1,
        groupName: 'Kurumsal Web' })
      expect(String(creates[0].tags || '').length).toBeGreaterThan(0)
      await expect(dlg.locator('[data-slot="reg-create-result"][data-state="done"]')).toHaveCount(1, { timeout: 15_000 })
    })

    test('madde 3: okuma hatası "okunamadı" + yeniden dene (asla "her şey izleniyor" değil); Envanter de kartı çizer', async ({ page }) => {
      test.setTimeout(120_000)
      // Geliştirme sunucusu StrictMode'da ilk okuma iki kez yapılır — "ilk istek" yerine bayrakla bozulur
      let fail = true
      await mockApi(page, { perms: PERMS })
      await page.route((u) => new URL(u).pathname === '/api/inventory/registrable-coverage', (route) => {
        if (fail) return route.fulfill(json({ success: false, error: 'Veritabanı zaman aşımı' }, 500))
        return route.fulfill(json({ success: true, data: { summary: { total: 1, monitored: 1, monitored_other: 0, paused: 0, unmonitored: 0,
          nearest_unmonitored_days: null, unknown_expiry: 0, unresolvable_hosts: 0 },
        items: [{ registrable: 'example.com', state: 'monitored', days: 300, host_count: 1, hosts: [], teams: [], create_team_ids: [], can_create: false }],
        truncated: false } }))
      })
      await page.goto('/?tab=domains')
      const cov = page.locator('[data-slot="reg-coverage"]')
      await expect(cov).toHaveAttribute('data-state', 'failed', { timeout: 60_000 })
      await expect(cov).not.toHaveAttribute('data-tone', 'ok')
      fail = false
      await cov.locator('[data-slot="reg-coverage-retry"]').click()
      await expect(cov).toHaveAttribute('data-state', 'ok')
      await expect(cov).toHaveAttribute('data-tone', 'ok')
      await expectLayout(page, '[data-slot="reg-coverage"]', { touch: vp.touch, label: 'envanter kapsama' })
    })
  })
}
