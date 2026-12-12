// /check sayfasından kuantum geçişi verilerine erişim (2026-12-12, kullanıcı isteği: "http://localhost:5173/check sayfası
// üzerinden de quantum sayfasındaki verilere ulaşılabilsin").
//
// Gerçek tarayıcıda, API mock'lu; dokunmatik telefon (390), dokunmatik tablet (768) ve masaüstü (1280):
//   - denetlenen adın kuantum hazırlık kartı (`pqc-ssl-card`) sonuçta çizilir;
//   - oturumsuz kurum özeti (`pcheck-pqc`): kalan gün + beş seviye kutucuğu — yalnız sayılar; okunamazsa "okunamadı" +
//     yeniden dene (asla sıfır); kapalıyken sayı yok, bağlantı kalır;
//   - "Kuantum Geçişi sayfasını aç" bağlantısı aynı sekmede `/?tab=quantum`'a gider: giriş yoksa giriş formu, girişten
//     SONRA Kuantum Geçişi sekmesi açılır (adresteki `?tab=` korunur);
//   - taşma yok, metin kesilmez, dokunma hedefleri ≥ 40 px.
import { test, expect } from '@playwright/test'
import { mockApi } from './support/monitorMocks.js'
import { mockPqc } from './support/pqcMocks.js'
import { GATE_VIEWPORTS, expectLayout, json } from './support/gateChecks.js'

const LONG_HOST = 'kurumsal-musteri-portali-ve-odeme-yonlendirme-servisi.example.com'
const SUMMARY = { deadline: '2027-03-15', days_left: 93, total: 1284,
  levels: { CRITICAL: 37, RISK: 512, PARTIAL: 88, READY: 590, UNKNOWN: 57 }, generated_at: '2026-12-12T09:00:00Z' }

const CHECK = {
  domain: LONG_HOST, port: 443, status: 'valid', subject: `CN=${LONG_HOST}`, issuer: 'CN=Kurumsal Örnek ECC CA, O=Örnek A.Ş., C=TR',
  issuer_cn: 'Kurumsal Örnek ECC CA', not_before: '2026-06-01T00:00:00Z', not_after: '2027-06-01T00:00:00Z', days_remaining: 171,
  san: [LONG_HOST], signature_algorithm: 'SHA256withECDSA', public_key_algorithm: 'EC', public_key_size: 256,
  chain_status: 'COMPLETE', trust_status: 'TRUSTED', revocation_status: 'GOOD', tls_version: 'TLSv1.3',
  cipher_suite: 'TLS_AES_128_GCM_SHA256', pq_key_exchange: 'SUPPORTED', pq_kex_group: 'X25519MLKEM768', tls13_supported: true,
  chrome_p256_ca: 'AFFECTED', chrome_p256_ca_subjects: ['CN=Kurumsal Örnek ECC CA'], chrome_p256_ca_link: 'INTERMEDIATE',
  via: 'direct', pqc_level: 'CRITICAL', pqc_reasons: ['CHROME_P256_CA', 'LEAF_P256'],
}

/** /check için API: oturum yok; özet `state.summary` ile değişir. */
async function mockCheckApi(page, state) {
  state.summaryCalls = 0
  await page.route((u) => new URL(u).pathname.startsWith('/api/'), async (route) => {
    const req = route.request()
    const p = new URL(req.url()).pathname
    if (p === '/api/branding') return route.fulfill(json({ success: true, data: { app_name: 'SiteMonitor', public_check: true } }))
    if (p === '/api/public/tls-check/config') return route.fulfill(json({ success: true, data: { proxy_available: false, apm_links: [] } }))
    if (p === '/api/public/pqc-summary') {
      state.summaryCalls++
      expect(await req.headerValue('cookie')).toBeFalsy()
      const s = state.summary
      if (s === 'failed') return route.fulfill(json({ success: false, code: 'PQC_SUMMARY_UNAVAILABLE', error: 'down' }, 503))
      if (s === 'disabled') return route.fulfill(json({ success: false, code: 'PQC_SUMMARY_DISABLED', error: 'off' }, 404))
      return route.fulfill(json({ success: true, data: SUMMARY }))
    }
    if (p === '/api/public/tls-check') return route.fulfill(json({ success: true, data: CHECK }))
    if (p === '/api/me') return route.fulfill(json({ success: false, error: 'Not authenticated' }, 401))
    return route.fulfill(json({ success: true, data: {} }))
  })
}

for (const vp of GATE_VIEWPORTS) {
  test.describe(`/check kuantum — ${vp.name} ${vp.width}`, () => {
    test.use({ viewport: { width: vp.width, height: vp.height }, hasTouch: vp.touch, isMobile: vp.touch })

    test('sonuçta kuantum kartı; kurum özeti sayılarla; bağlantı; sığar, kesilmez, ≥ 40 px', async ({ page }) => {
      test.setTimeout(90_000)
      await page.addInitScript(() => localStorage.setItem('site-monitor-lang', 'tr'))
      const state = { summary: 'ok' }
      await mockCheckApi(page, state)
      await page.goto(`/check?host=${LONG_HOST}`)
      const card = page.locator('[data-slot="pqc-ssl-card"]')
      await expect(card).toBeVisible({ timeout: 30_000 })
      await expect(card).toHaveAttribute('data-level', 'CRITICAL')
      await expect(page.locator('[data-slot="pqc-ssl-reason"][data-code="CHROME_P256_CA"]')).toBeVisible()

      const sum = page.locator('[data-slot="pcheck-pqc"][data-state="ok"]')
      await expect(sum).toBeVisible()
      await expect(sum.locator('[data-slot="pcheck-pqc-tile"]')).toHaveCount(5)
      await expect(sum.locator('[data-slot="pcheck-pqc-tile"][data-level="RISK"]')).toContainText('512')
      await expect(sum.locator('[data-slot="pcheck-pqc-days"]')).toContainText('93 gün kaldı')
      await expect(sum.locator('[data-slot="pcheck-pqc-total"]')).toContainText('1.284')
      // Yalnız sayılar: hiçbir alan adı / takım / CA adı yok
      const text = await sum.innerText()
      expect(text).not.toContain('example.com')
      expect(text).not.toContain('CN=')
      const link = sum.locator('[data-slot="pcheck-pqc-open"]')
      await expect(link).toHaveAttribute('href', '/?tab=quantum')
      expect(await link.getAttribute('target')).toBeNull()

      await sum.scrollIntoViewIfNeeded()
      await expectLayout(page, '[data-slot="pcheck-pqc"]', { touch: vp.touch, label: `kurum özeti @${vp.name}` })
      await expectLayout(page, '[data-slot="pqc-ssl-card"]', { touch: vp.touch, label: `kuantum kartı @${vp.name}` })
    })

    test('özet okunamazsa "okunamadı" + yeniden dene (sıfır yok); kapalıyken yalnız bağlantı', async ({ page }) => {
      test.setTimeout(90_000)
      await page.addInitScript(() => localStorage.setItem('site-monitor-lang', 'tr'))
      const state = { summary: 'failed' }
      await mockCheckApi(page, state)
      await page.goto('/check')
      const failed = page.locator('[data-slot="pcheck-pqc"][data-state="failed"]')
      await expect(failed).toBeVisible({ timeout: 30_000 })
      await expect(failed).toContainText('okunamadı')
      await expect(failed.locator('[data-slot="pcheck-pqc-tile"]')).toHaveCount(0)
      await expectLayout(page, '[data-slot="pcheck-pqc"]', { touch: vp.touch, label: `özet okunamadı @${vp.name}` })
      state.summary = 'ok'
      await failed.locator('[data-slot="pcheck-pqc-retry"]').click()
      await expect(page.locator('[data-slot="pcheck-pqc"][data-state="ok"]')).toBeVisible()

      state.summary = 'disabled'
      await page.reload()
      const hidden = page.locator('[data-slot="pcheck-pqc"][data-state="hidden"]')
      await expect(hidden).toBeVisible({ timeout: 30_000 })
      await expect(hidden.locator('[data-slot="pcheck-pqc-tile"]')).toHaveCount(0)
      await expect(hidden.locator('[data-slot="pcheck-pqc-open"]')).toBeVisible()
      await expectLayout(page, '[data-slot="pcheck-pqc"]', { touch: vp.touch, label: `özet kapalı @${vp.name}` })
    })
  })
}

test.describe('/check → Kuantum Geçişi (giriş sonrası sekme korunur)', () => {
  test.use({ viewport: { width: 1280, height: 800 } })

  test('bağlantı → giriş formu → girişten sonra ?tab=quantum açılır', async ({ page }) => {
    test.setTimeout(120_000)
    await page.addInitScript(() => localStorage.setItem('site-monitor-lang', 'tr'))
    const state = { summary: 'ok', authed: false }
    await mockApi(page)
    await mockPqc(page)
    const ME = {
      success: true, username: 'demo', display_name: 'Demo Kullanıcı', system_role: 'ADMIN', global_admin: true,
      team_id: 1, team_name: 'Takım A', team_ids: [1], team_names: ['Takım A'], tour: { status: 'dismissed', version: 99 },
    }
    await page.route((u) => new URL(u).pathname.startsWith('/api/'), async (route) => {
      const req = route.request()
      const p = new URL(req.url()).pathname
      if (p === '/api/public/pqc-summary') return route.fulfill(json({ success: true, data: SUMMARY }))
      if (p === '/api/public/tls-check/config') return route.fulfill(json({ success: true, data: {} }))
      if (p === '/api/public/login-methods') return route.fulfill(json({ success: true, ldap: true, otp_push: false, otp_email: false }))
      if (p === '/api/login' && req.method() === 'POST') { state.authed = true; return route.fulfill(json(ME)) }
      if (p === '/api/me') return state.authed ? route.fulfill(json(ME)) : route.fulfill(json({ success: false, error: 'Not authenticated' }, 401))
      return route.fallback()
    })
    await page.goto('/check')
    const link = page.locator('[data-slot="pcheck-pqc-open"]')
    await expect(link).toBeVisible({ timeout: 30_000 })
    await link.click()
    await page.waitForURL(/\/\?tab=quantum$/)
    await page.waitForSelector('#lp-user', { timeout: 60_000 })
    await page.fill('#lp-user', 'demo')
    await page.fill('#lp-pass', 'Parola.2026')
    await page.locator('form.lp-form').evaluate((f) => f.requestSubmit())
    await expect(page.locator('[data-slot="pqp-page"]')).toBeVisible({ timeout: 60_000 })
    expect(new URL(page.url()).searchParams.get('tab')).toBe('quantum')
  })
})
