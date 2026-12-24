import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { CERTS, PERMS, mockCertApi } from './support/certMocks.js'

// 2026-12-24 (kullanıcı: "desteklenen TLS sürümleri kartta görünsün — protokol şeridi; Tüm Sertifikalar'da sütun +
// süzgeç, sertifika penceresinde ayrıntı, panoda süzgeç kısayolu"; aynı gün: "kartta şeridi küçültelim, TLS'e tıklayınca
// ayrıntı versin"): kartın durum satırında TLS notunun yanında küçük "TLS 1.0, 1.2" rozeti (eski sürüm açık uyarı
// tonunda), dokununca her sürüm sözle açılır ve ekrana sığar; "Sertifika penceresinde aç"
// Sağlık sekmesindeki sürüm tablosunu açar; panoda "Eski TLS açık (N)" kısayolu kartları süzer; Tüm Sertifikalar'da
// "TLS sürümleri" sütunu ve `c_tlsv` süzgeci (sunucuya `filter_tls`). Telefon 390 ve tablet 768 GERÇEK dokunmatik,
// masaüstü 1280: yatay taşma yok, kırpılma yok, dokunma hedefleri ≥ 40 px.
const iso = (msAgo = 0) => new Date(Date.now() - msAgo).toISOString().slice(0, 19)
const LONG_CIPHER = 'TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384_WITH_A_VERY_LONG_SUFFIX_FOR_WRAPPING'
const versions = (a, b, c, d, extra = {}) => ({ status: 'OK', '1.0': a, '1.1': b, '1.2': c, '1.3': d,
  probed_at: iso(7_200_000) + 'Z', via: 'direct', ocsp: 'on', weak_cipher: 'off', preferred_cipher: LONG_CIPHER, ...extra })
const ROWS = CERTS.map((c, i) => {
  if (i === 0) return { ...c, tls_versions: versions('on', 'off', 'on', 'off'), tls_negotiated: '1.2', tls_mode_used: 'browser',
    tls_grade: 'B', tls_grade_reasons: ['TLS10_ENABLED', 'NO_TLS13'] }
  // profil 1.3'e "kapalı" dedi ama son bağlantı 1.3 → sunucu bilinmiyor + çelişki yazar
  if (i === 1) return { ...c, tls_versions: versions('off', 'off', 'on', 'unknown', { conflict: ['1.3'] }), tls_negotiated: '1.3',
    tls_grade: 'A', tls_grade_reasons: [] }
  if (i === 2) return { ...c, tls_versions: { status: 'PENDING', '1.0': 'unknown', '1.1': 'unknown', '1.2': 'unknown', '1.3': 'unknown' } }
  return c
})
const DOMAIN = ROWS[0].domain
const DETAIL = {
  domain: DOMAIN, port: 443, rubric_version: 1, state: 'graded', state_reason: null, grade: 'B',
  reasons: [{ code: 'TLS10_ENABLED', cap: 'B' }, { code: 'NO_TLS13', cap: 'A' }],
  decisive: ['TLS10_ENABLED'], notes: [],
  profile: {
    status: 'OK', probed_at: iso(7_200_000), via: 'direct', port: 443,
    protocols: { tls13: 'NO', tls12: 'YES', tls11: 'NO', tls10: 'YES' },
    ocsp_stapling: 'YES', weak_cipher: 'NO', weak_cipher_suite: null, preferred_cipher: LONG_CIPHER, error: null,
    duration_ms: 1840, trigger: 'SCHEDULED',
  },
  negotiated: { tls_version: 'TLSv1.2', cipher_suite: LONG_CIPHER, tls_mode_used: 'browser', checked_at: iso(600_000) },
  hsts: { status: null, checked_at: null, max_age_days: null, min_days: 180 },
  history: [], drop: null, can_rescan: true,
  tls_versions: ROWS[0].tls_versions, tls_negotiated: '1.2',
}
const FACETS = { all: ROWS.length, levels: { valid: ROWS.length }, windows: {}, teams: [], no_team: ROWS.length, insecure: 0,
  tiers: {}, nonstd_port: 0, trust: {}, grades: {},
  tls_versions: { legacy_on: 1, no_tls13: 1, tls13_only: 0, unknown: 2 } }
const VIEWPORTS = [
  { name: 'phone', width: 390, height: 844, touch: true },
  { name: 'tablet', width: 768, height: 1024, touch: true },
  { name: 'desktop', width: 1280, height: 800, touch: false },
]

async function mockTlsVersions(page, listCalls) {
  // İlk kart ZENGİN (card-extras satırı var), ikincisi KOMPAKT — rozet iki yoğunlukta da not rozetiyle aynı boyda olmalı
  await page.route((u) => new URL(u).pathname === '/api/certificates/card-extras', (route) => route.fulfill({
    status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: { [ROWS[0].domain]: { health: { ok: 9, evaluated: 9, failed: [] }, alerts: { count: 0 } } }, timestamp: iso() }),
  }))
  await page.route((u) => new URL(u).pathname === '/api/certificates', (route) => route.fulfill({
    status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: ROWS, timestamp: iso() }),
  }))
  await page.route((u) => /^\/api\/certificates\/[^/]+\/tls-grade$/.test(new URL(u).pathname), (route) => route.fulfill({
    status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: DETAIL, timestamp: iso() }),
  }))
  await page.route((u) => new URL(u).pathname === '/api/tls-grade/drops', (route) => route.fulfill({
    status: 200, contentType: 'application/json', body: JSON.stringify({ success: true, data: { days: 30, rows: [], coverage: null }, timestamp: iso() }),
  }))
  await page.route((u) => new URL(u).pathname === '/api/certificates/list', (route) => {
    const q = Object.fromEntries(new URL(route.request().url()).searchParams)
    listCalls.push(q)
    const data = q.filter_tls === 'legacy_on' ? ROWS.filter((r) => r.tls_versions?.['1.0'] === 'on' || r.tls_versions?.['1.1'] === 'on') : ROWS
    return route.fulfill({
      status: 200, contentType: 'application/json', body: JSON.stringify({
        success: true, data, facets: FACETS, shared: {}, scope: 'mine', visible_to_all: false,
        pagination: { current_page: 1, per_page: 25, total: data.length, total_pages: 1 }, timestamp: iso(),
      }),
    })
  })
}

async function noPageOverflow(page) {
  const overflow = await page.evaluate(() => document.documentElement.scrollWidth - document.documentElement.clientWidth)
  expect(overflow, 'yatay taşma').toBeLessThanOrEqual(1)
}

async function fitsViewport(locator, vp) {
  const box = await locator.boundingBox()
  expect(box.x).toBeGreaterThanOrEqual(-1)
  expect(box.x + box.width).toBeLessThanOrEqual(vp.width + 1)
}

/** Kırpılmış metin: kutusundan geniş / taşan öğe (yalnız ekran okuyucu metni hariç). */
async function clipped(locator) {
  return locator.evaluate((root) => [...root.querySelectorAll('*')]
    .filter((el) => !el.closest('.sr-only') && el.children.length === 0 && el.textContent.trim())
    .filter((el) => el.scrollWidth - el.clientWidth > 1)
    .map((el) => el.textContent.trim().slice(0, 60)))
}

for (const vp of VIEWPORTS) {
  test.describe(`TLS sürümleri (${vp.name} ${vp.width})`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('kart rozeti + açılır ayrıntı + pencere bölümü + pano kısayolu', async ({ page }) => {
      test.setTimeout(150_000)
      const calls = []
      await mockApi(page, { perms: { ...PERMS, 'diagnostics.run': { execute: true } } })
      await mockCertApi(page)
      await mockTlsVersions(page, calls)
      await page.goto('/?tab=dashboard')
      const grid = page.locator('[data-slot="cert-grid"]')
      const card = grid.locator(`[data-slot="card"][data-domain="${DOMAIN}"]`)
      await expect(card).toBeVisible({ timeout: 20_000 })

      // 1) Rozet: durum satırında, TLS notunun yanında ve onunla aynı boyda; açık sürümler aralık olarak, eski sürüm
      //    açık = uyarı; kartta dört bölümlü şerit YOK. Ölçülmemiş kartta kesikli "?"; alansız kartta hiçbir şey.
      const badge = card.locator('[data-slot="tls-versions"]')
      await expect(badge).toHaveAttribute('data-variant', 'badge')
      await expect(badge).toHaveAttribute('data-legacy', 'true')
      await expect(badge).toHaveAttribute('data-tone', 'warn')
      await expect(badge.locator('[data-slot="tls-versions-badge-text"]')).toHaveText('1.0, 1.2')
      await expect(card.locator('[data-slot="tls-versions-seg"]')).toHaveCount(0)
      // Zengin kart: not rozeti "TLS B"; kompakt kart (çelişkili satır): not rozeti yalnız harf — iki yoğunlukta da aynı boy / satır
      await expect(card.locator('[data-slot="cert-extras"]')).toHaveCount(1)
      await expect(grid.locator(`[data-slot="card"][data-domain="${ROWS[1].domain}"] [data-slot="cert-extras"]`)).toHaveCount(0)
      for (const c of [card, grid.locator(`[data-slot="card"][data-domain="${ROWS[1].domain}"]`)]) {
        const gb = await c.locator('[data-slot="tls-grade"]').boundingBox()
        const bb = await c.locator('[data-slot="tls-versions"]').boundingBox()
        const ib = await c.locator('[data-slot="cert-issuer-line"]').boundingBox()
        expect(Math.abs(bb.height - gb.height), 'not rozetiyle aynı boy').toBeLessThanOrEqual(1.5)
        expect(Math.abs((bb.y + bb.height / 2) - (gb.y + gb.height / 2)), 'not rozetiyle aynı satır').toBeLessThanOrEqual(2)
        expect(bb.y + bb.height, 'veren satırının üstünde (durum satırında)').toBeLessThanOrEqual(ib.y + 1)
      }
      const badgeBox = await badge.boundingBox()
      const pending = grid.locator(`[data-slot="card"][data-domain="${ROWS[2].domain}"] [data-slot="tls-versions"]`)
      await expect(pending).toHaveAttribute('data-mode', 'pending')
      await expect(pending).toHaveAttribute('data-tone', 'unknown')
      await expect(pending.locator('[data-slot="tls-versions-badge-text"]')).toHaveText('?')
      await expect(grid.locator(`[data-slot="card"][data-domain="${ROWS[3].domain}"] [data-slot="tls-versions"]`)).toHaveCount(0)
      // Çelişki: 1.3 sunucuda bilinmiyor → aralık yalnız 1.2 + "!" işareti, uyarı tonu (yeşil değil)
      const conflictCard = grid.locator(`[data-slot="card"][data-domain="${ROWS[1].domain}"]`)
      const conflictBadge = conflictCard.locator('[data-slot="tls-versions"]')
      await expect(conflictBadge).toHaveAttribute('data-tone', 'warn')
      await expect(conflictBadge.locator('[data-slot="tls-versions-badge-text"]')).toHaveText('1.2')
      await expect(conflictBadge.locator('[data-slot="tls-versions-badge-mark"]')).toHaveText('!')
      await expect(conflictCard.locator('[data-slot="tls-versions-trigger"]')).toHaveAttribute('aria-label', /profile and last connection disagree/)
      expect(await clipped(conflictBadge), 'çelişki rozetinde kırpılan metin').toEqual([])
      const trigger = card.locator('[data-slot="tls-versions-trigger"]')
      if (vp.touch) {
        const tb = await trigger.boundingBox()
        expect(tb.height, 'dokunma hedefi yüksekliği').toBeGreaterThanOrEqual(39)
      }
      expect(await clipped(badge), 'rozette kırpılan metin').toEqual([])
      // Kartın kendi içeriği taşmaz (rozet eklenince durum satırı sarar, kart dışına çıkmaz)
      const cardBox = await card.boundingBox()
      expect(badgeBox.x + badgeBox.width, 'rozet kartın içinde').toBeLessThanOrEqual(cardBox.x + cardBox.width + 1)
      await noPageOverflow(page)
      await card.screenshot({ path: `test-results/tls-versions-card-${vp.name}.png` })

      // 2) Açılır ayrıntı: dört sürüm sözle, ekrana sığar, kırpılma yok; kart penceresi açılmaz
      await trigger.click()
      const detail = page.locator('[data-slot="tls-versions-detail"]')
      await expect(detail).toBeVisible()
      await expect(detail.locator('[data-slot="tls-versions-row"]')).toHaveCount(4)
      await expect(page.locator('[data-slot="cert-modal-title"]')).toHaveCount(0)
      // kart rozetinin kutusunda renk açıklaması yok (sürümler sözle yazılı; açıklama tablo şeridinde)
      await expect(detail.locator('[data-slot="tls-versions-legend"]')).toHaveCount(0)
      // Yatayda ve DİKEYDE ekrana sığar (uzun içerik gövdede kayar; üstü ekran dışına taşmaz)
      await expect.poll(async () => {
        const b = await detail.boundingBox()
        return b.x >= -1 && b.x + b.width <= vp.width + 1 && b.y >= -1 && b.y + b.height <= vp.height + 1
      }).toBe(true)
      await fitsViewport(detail, vp)
      expect(await clipped(detail), 'açılır ayrıntıda kırpılan metin').toEqual([])
      const open = detail.locator('[data-slot="tls-versions-open"]')
      if (vp.touch) await expect.poll(async () => (await open.boundingBox()).height).toBeGreaterThanOrEqual(39)
      await noPageOverflow(page)
      await page.screenshot({ path: `test-results/tls-versions-popover-${vp.name}.png` })

      // 3) Pencerede Sağlık sekmesi: sürüm tablosu + yeniden ölç düğmesi; bölüm taşmaz
      await open.click()
      const section = page.locator('[data-slot="tls-versions-section"]')
      await expect(section).toBeVisible({ timeout: 15_000 })
      await expect(section.locator('[data-slot="tls-versions-table-row"]')).toHaveCount(4)
      await expect(section.locator('[data-slot="tls-versions-table-row"][data-version="1.0"]')).toHaveAttribute('data-state', 'on')
      await expect(section.locator('[data-slot="tls-versions-table-row"][data-version="1.3"]')).toHaveAttribute('data-state', 'off')
      // anlaşılan şifre takımı yalnız burada (pencere ayrıntısının negotiated.cipher_suite alanı)
      await expect(section.locator('[data-slot="tls-versions-section-negotiated"]')).toHaveText(`TLS 1.2 · ${LONG_CIPHER}`)
      const rescan = section.locator('[data-slot="tls-versions-rescan"]')
      await expect(rescan).toBeVisible()
      // TEK yeniden tarama düğmesi: TLS notu bölümü kendi düğmesini ve protokol satırlarını çizmez
      await expect(page.locator('[data-slot="tls-grade-rescan"]')).toHaveCount(0)
      await expect(page.locator('[data-slot="tls-grade-section"] [data-slot="tls-proto"]')).toHaveCount(0)
      if (vp.touch) expect((await rescan.boundingBox()).height).toBeGreaterThanOrEqual(39)
      await fitsViewport(section, vp)
      const inner = await section.evaluate((el) => el.scrollWidth - el.clientWidth)
      expect(inner, 'bölüm içi taşma').toBeLessThanOrEqual(1)
      expect(await clipped(section), 'bölümde kırpılan metin').toEqual([])
      await section.screenshot({ path: `test-results/tls-versions-section-${vp.name}.png` })
      await page.keyboard.press('Escape')
      await expect(section).toHaveCount(0)

      // 4) Pano kısayolu: yalnız eski sürüm açık kart kalır; ikinci basış kaldırır
      const chip = page.locator('[data-slot="tls-legacy-chip"]')
      await expect(chip).toHaveAttribute('aria-pressed', 'false')
      if (vp.touch) expect((await chip.boundingBox()).height).toBeGreaterThanOrEqual(39)
      await chip.click()
      await expect(grid.locator('[data-slot="card"]')).toHaveCount(1)
      await expect(grid.locator(`[data-slot="card"][data-domain="${DOMAIN}"]`)).toBeVisible()
      await expect(chip).toHaveAttribute('aria-pressed', 'true')
      await noPageOverflow(page)
      await chip.click()
      await expect(grid.locator('[data-slot="card"]')).toHaveCount(ROWS.length)
    })

    test('Tüm Sertifikalar: sütun + c_tlsv süzgeci + kısayol', async ({ page }) => {
      test.setTimeout(120_000)
      const calls = []
      await mockApi(page, { perms: PERMS })
      await mockCertApi(page)
      await mockTlsVersions(page, calls)
      await page.addInitScript(() => localStorage.setItem('certtable-view', JSON.stringify({ cols: ['domain', 'status', 'tlsv'] })))
      await page.goto('/?tab=all&c_tlsv=legacy_on')
      await expect.poll(() => calls.some((q) => q.filter_tls === 'legacy_on'), { timeout: 20_000 }).toBe(true)
      const filterChip = page.locator('[data-filter-chip="tlsv"]')
      await expect(filterChip.first()).toBeVisible()
      await expect(filterChip.first()).toContainText('TLS versions')
      const quick = page.locator('[data-slot="tls-legacy-chip"]')
      await expect(quick).toHaveAttribute('aria-pressed', 'true')
      if (vp.touch) expect((await quick.boundingBox()).height).toBeGreaterThanOrEqual(39)
      const strip = page.locator('[data-slot="cert-table"] [data-slot="tls-versions"]').first()
      await expect(strip).toHaveAttribute('data-legacy', 'true')
      const trig = strip.locator('[data-slot="tls-versions-trigger"]')
      if (vp.touch) expect((await trig.boundingBox()).height).toBeGreaterThanOrEqual(39)
      await noPageOverflow(page)
      await trig.click()
      const detail = page.locator('[data-slot="tls-versions-detail"]')
      await expect(detail).toBeVisible()
      // tablo şeridinin kutusunda renk açıklaması var (bölümler renkle çizilir)
      await expect(detail.locator('[data-slot="tls-versions-legend"]')).toHaveCount(1)
      await expect.poll(async () => {
        const b = await detail.boundingBox()
        return b.x >= -1 && b.x + b.width <= vp.width + 1 && b.y >= -1 && b.y + b.height <= vp.height + 1
      }).toBe(true)
      expect(await clipped(detail), 'açılır ayrıntıda kırpılan metin').toEqual([])
      await page.keyboard.press('Escape')
      // Kısayolun ikinci basışı süzgeci kaldırır
      await quick.click()
      await expect.poll(() => calls.at(-1)?.filter_tls, { timeout: 15_000 }).toBeUndefined()
      await expect(quick).toHaveAttribute('aria-pressed', 'false')
      await noPageOverflow(page)
      await page.screenshot({ path: `test-results/tls-versions-table-${vp.name}.png` })
    })
  })
}
